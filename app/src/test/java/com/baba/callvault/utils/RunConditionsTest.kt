/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.ConditionEvent.Arm
import com.baba.callvault.utils.ConditionEvent.Broadcast
import com.baba.callvault.utils.ConditionEvent.NetBlocked
import com.baba.callvault.utils.ConditionEvent.NetCapsChanged
import com.baba.callvault.utils.ConditionEvent.NetLost
import com.baba.callvault.utils.ConditionEvent.Read
import com.baba.callvault.utils.ConditionEvent.Tick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * BabApps #597 commit 1: the event state machine (design r2 §3.1-§3.2, tests T11 and T22; delta C17, test T42 state-machine
 * half). Pure: events in, state out, with an explicit `now`.
 */
class RunConditionsTest {

    private val wifi = NetCaps(internet = true, validated = true, notMetered = true, notRoaming = true)
    private val mobile = NetCaps(internet = true, validated = true, notMetered = false, notRoaming = true)
    private val roaming = NetCaps(internet = true, validated = true, notMetered = false, notRoaming = false)
    private val unvalidatedWifi = wifi.copy(validated = false)

    private fun needs(vararg n: ConditionNeed) = RunNeeds(n.toSet())

    /** Folds [events] (each with its time) from the initial state. */
    private fun run(needs: RunNeeds, vararg events: Pair<Long, ConditionEvent>): ConditionState =
        events.fold(RunConditions.initial(needs)) { s, (now, e) -> RunConditions.reduce(s, e, now) }

    private fun started(needs: RunNeeds, read: Read): ConditionState =
        run(needs, 0L to read, 0L to Arm).also { assertNull("the start check passes", RunConditions.unmetAtStart(it)) }

    private fun ConditionState.then(now: Long, e: ConditionEvent) = RunConditions.reduce(this, e, now)

    // ---- T22: event order

    @Test
    fun `a broadcast that arrives before the start read wins over the read`() {
        val charging = needs(ConditionNeed.CHARGING)
        // POWER_DISCONNECTED lands between registration and the read, while the sticky intent still says plugged.
        val s = run(charging, 0L to Broadcast(ConditionNeed.CHARGING, false), 1L to Read(mapOf(ConditionNeed.CHARGING to true), null))
        assertEquals(ConditionNeed.CHARGING, RunConditions.unmetAtStart(s))
        // And the other way round: a plug-in event before a read that says unplugged.
        val t = run(charging, 0L to Broadcast(ConditionNeed.CHARGING, true), 1L to Read(mapOf(ConditionNeed.CHARGING to false), null))
        assertNull(RunConditions.unmetAtStart(t))
    }

    @Test
    fun `a network event before the start read wins over the read`() {
        val unmetered = needs(ConditionNeed.UNMETERED)
        val s = run(unmetered, 0L to NetCapsChanged(2, mobile), 1L to Read(emptyMap(), NetRead.Seen(1, wifi)))
        assertEquals(ConditionNeed.UNMETERED, RunConditions.unmetAtStart(s))
    }

    @Test
    fun `a broadcast after the start ends the run at once, and only the first loss is kept`() {
        val both = needs(ConditionNeed.CHARGING, ConditionNeed.BATTERY_NOT_LOW)
        val s = started(both, Read(mapOf(ConditionNeed.CHARGING to true, ConditionNeed.BATTERY_NOT_LOW to true), null))
            .then(500, Broadcast(ConditionNeed.CHARGING, false))
            .then(900, Broadcast(ConditionNeed.BATTERY_NOT_LOW, false))
        assertEquals(ConditionNeed.CHARGING, s.lost)
        assertEquals(500L, s.lostAt)
    }

    @Test
    fun `a broadcast for a need the run does not have is ignored`() {
        val s = started(needs(ConditionNeed.BATTERY_NOT_LOW), Read(mapOf(ConditionNeed.BATTERY_NOT_LOW to true), null))
            .then(1, Broadcast(ConditionNeed.CHARGING, false))
        assertNull(s.lost)
        assertEquals("nothing is kept for a need the run does not have", mapOf(ConditionNeed.BATTERY_NOT_LOW to true), s.met)
        assertEquals(ConditionNeed.BATTERY_NOT_LOW, s.then(2, Broadcast(ConditionNeed.BATTERY_NOT_LOW, false)).lost)
    }

    // ---- T11: grace

    @Test
    fun `CONNECTED, the network lost and back within 3 s is no stop, and 3 s without it is`() {
        var s = started(needs(ConditionNeed.CONNECTED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(1_000, NetLost(1))
        assertEquals(4_000L, RunConditions.graceDeadline(s))
        s = s.then(2_000, NetCapsChanged(2, mobile)).then(4_000, Tick)
        assertNull("back within the grace", s.lost)
        assertNull("the grace was cancelled", RunConditions.graceDeadline(s))
        s = s.then(10_000, NetLost(2)).then(12_999, Tick)
        assertNull("still inside the new grace", s.lost)
        s = s.then(13_000, Tick)
        assertEquals(ConditionNeed.CONNECTED, s.lost)
    }

    @Test
    fun `a grace is measured from its own start, never from an earlier one`() {
        var s = started(needs(ConditionNeed.CONNECTED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(0, NetLost(1))
            .then(1_000, NetCapsChanged(2, wifi))
            .then(10_000, NetLost(2))
            .then(11_000, Tick)
        assertNull("a satisfying event cancelled the first grace", s.lost)
        s = s.then(13_000, Tick)
        assertEquals(ConditionNeed.CONNECTED, s.lost)
    }

    @Test
    fun `CONNECTED, VALIDATED lost takes the grace, and an unvalidated network is not met`() {
        assertEquals(ConditionNeed.CONNECTED, RunConditions.unmetAtStart(run(needs(ConditionNeed.CONNECTED), 0L to Read(emptyMap(), NetRead.Seen(1, unvalidatedWifi)))))
        var s = started(needs(ConditionNeed.CONNECTED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(100, NetCapsChanged(1, unvalidatedWifi))
            .then(3_099, Tick)
        assertNull(s.lost)
        s = s.then(3_100, Tick)
        assertEquals(ConditionNeed.CONNECTED, s.lost)
    }

    @Test
    fun `UNMETERED, a metered default is an immediate stop`() {
        val s = started(needs(ConditionNeed.UNMETERED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(700, NetCapsChanged(2, mobile))
        assertEquals(ConditionNeed.UNMETERED, s.lost)
        assertEquals(700L, s.lostAt)
    }

    @Test
    fun `UNMETERED, onLost then metered capabilities inside the grace is an immediate stop`() {
        var s = started(needs(ConditionNeed.UNMETERED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(100, NetLost(1))
        assertNull(s.lost)
        s = s.then(600, NetCapsChanged(2, mobile))
        assertEquals(ConditionNeed.UNMETERED, s.lost)
        assertEquals(600L, s.lostAt)
    }

    @Test
    fun `UNMETERED, no network for 3 s is a stop`() {
        var s = started(needs(ConditionNeed.UNMETERED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(100, NetLost(1))
            .then(3_099, Tick)
        assertNull(s.lost)
        s = s.then(3_100, Tick)
        assertEquals(ConditionNeed.UNMETERED, s.lost)
    }

    @Test
    fun `UNMETERED without VALIDATED is met, as WorkManager's own rule`() {
        val s = started(needs(ConditionNeed.UNMETERED), Read(emptyMap(), NetRead.Seen(1, unvalidatedWifi)))
        assertEquals(ConditionNeed.UNMETERED, s.then(5, NetCapsChanged(1, mobile)).lost)
    }

    @Test
    fun `NOT_ROAMING, a roaming default is an immediate stop and mobile data satisfies it`() {
        var s = started(needs(ConditionNeed.NOT_ROAMING), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(100, NetLost(1))
            .then(200, NetCapsChanged(2, mobile))
            .then(10_000, Tick)
        assertNull("a Wi-Fi to mobile hand-over is no stop", s.lost)
        s = s.then(10_500, NetCapsChanged(2, roaming))
        assertEquals(ConditionNeed.NOT_ROAMING, s.lost)
        assertEquals(10_500L, s.lostAt)
    }

    @Test
    fun `the loss of a network that is not the current default is ignored`() {
        // After a hand-over the old network's onLost arrives after the new default's capabilities.
        var s = started(needs(ConditionNeed.UNMETERED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(100, NetCapsChanged(2, wifi))
            .then(200, NetLost(1))
            .then(5_000, Tick)
        assertNull(s.lost)
        s = s.then(6_000, NetLost(2)).then(9_000, Tick)
        assertEquals(ConditionNeed.UNMETERED, s.lost)
    }

    @Test
    fun `a network read that threw counts as met, and an event still decides`() {
        val s = run(needs(ConditionNeed.UNMETERED), 0L to Read(emptyMap(), NetRead.Unreadable), 0L to Arm)
        assertNull(RunConditions.unmetAtStart(s))
        assertEquals(ConditionNeed.UNMETERED, s.then(10, NetCapsChanged(3, mobile)).lost)
    }

    // ---- T42, state-machine half (delta C17)

    @Test
    fun `UNMETERED, a blocked default is a loss after the grace`() {
        var s = started(needs(ConditionNeed.UNMETERED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(1_000, NetBlocked(1, true))
        assertEquals(4_000L, RunConditions.graceDeadline(s))
        s = s.then(3_999, Tick)
        assertNull(s.lost)
        s = s.then(4_000, Tick)
        assertEquals(ConditionNeed.UNMETERED, s.lost)
    }

    @Test
    fun `CONNECTED, blocked then unblocked inside the grace is no stop, and blocked again past it is`() {
        var s = started(needs(ConditionNeed.CONNECTED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(0, NetBlocked(1, true))
            .then(2_000, NetBlocked(1, false))
            .then(5_000, Tick)
        assertNull(s.lost)
        s = s.then(6_000, NetBlocked(1, true)).then(9_000, Tick)
        assertEquals(ConditionNeed.CONNECTED, s.lost)
    }

    @Test
    fun `the blocked status of a network that is not the default is ignored`() {
        var s = started(needs(ConditionNeed.CONNECTED), Read(emptyMap(), NetRead.Seen(1, wifi)))
            .then(0, NetBlocked(7, true))
            .then(5_000, Tick)
        assertNull(s.lost)
        s = s.then(6_000, NetBlocked(1, true)).then(9_000, Tick)
        assertEquals(ConditionNeed.CONNECTED, s.lost)
    }
}
