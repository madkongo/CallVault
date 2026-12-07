/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ApplicationExitInfo
import com.baba.callvault.server.StoppedReturnPolicy
import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import com.baba.callvault.system.health.OemKillNotice.State
import com.baba.callvault.system.health.OemKillNotice.Variant
import com.baba.callvault.system.health.OemKillNotice.Why
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #533 design 3.2: the first phone kill is told with a card and one notification; later ones only the card; honest when it held or capped. */
class OemKillNoticeTest {

    private val pkg = "com.baba.callvault"
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val now = 100 * day

    private fun exit(ago: Long, text: String? = "iAwareR[SmartClean] -1ms(fg-service)", reason: Int = ApplicationExitInfo.REASON_OTHER, importance: Int? = 125, proc: String? = pkg) =
        ExitRecord(now - ago, reason, text, 100 + (ago / 1000).toInt(), proc, importance)

    private fun kills(vararg ago: Long) = OemKillNotice.consider(ago.map { exit(it) }, pkg)
    private fun decide(kills: List<OemKillNotice.Kill>, state: State = State(), on: Boolean = true) = OemKillNotice.decide(kills, state, now, on)

    // ---- which exits are told ----

    @Test
    fun `an anchored phone kill is considered, an idle eviction and an unnamed kill are not`() {
        assertEquals(1, OemKillNotice.consider(listOf(exit(hour)), pkg).size)
        assertTrue("a cached app's idle kill cost nothing", OemKillNotice.consider(listOf(exit(hour, importance = 400)), pkg).isEmpty())
        assertTrue(OemKillNotice.consider(listOf(exit(hour, text = "[KILL UID] Foreground kill")), pkg).isEmpty())
        assertTrue("an unreadable importance is not anchored", OemKillNotice.consider(listOf(exit(hour, importance = null)), pkg).isEmpty())
    }

    @Test
    fun `a phone force stop is considered at any importance because it left the app stopped`() {
        val stop = exit(hour, text = "[FORCE STOP] stop $pkg due to from pid 2959 (system) iAwareR[PowerGenie abnormal cpu load] -1ms", reason = ApplicationExitInfo.REASON_USER_REQUESTED, importance = 400)
        assertEquals(1, OemKillNotice.consider(listOf(stop), pkg).size)
    }

    @Test
    fun `the user's own force stop is never considered`() {
        val stop = exit(hour, text = "[FORCE STOP] stop $pkg due to from pid 3011 (com.android.settings)", reason = ApplicationExitInfo.REASON_USER_REQUESTED, importance = 100)
        assertTrue(OemKillNotice.consider(listOf(stop), pkg).isEmpty())
    }

    @Test
    fun `another process of the app is not considered, two records of one kill are one`() {
        assertTrue(OemKillNotice.consider(listOf(exit(hour, proc = "$pkg:drive")), pkg).isEmpty())
        assertEquals(1, OemKillNotice.consider(listOf(exit(hour), exit(hour - 2_000)), pkg).size)
    }

    @Test
    fun `a plain memory kill with no phone tag is left to the kill card`() {
        assertTrue(OemKillNotice.consider(listOf(exit(hour, text = null, reason = ApplicationExitInfo.REASON_LOW_MEMORY)), pkg).isEmpty())
        assertEquals(1, OemKillNotice.consider(listOf(exit(hour, text = "iAwareR[LowMem](fg-service) -1ms", reason = ApplicationExitInfo.REASON_SIGNALED)), pkg).size)
    }

    // ---- what is shown ----

    @Test
    fun `the first kill shows the card and one notification`() {
        val d = decide(kills(hour))
        assertEquals(Variant.PHONE_CLOSED, d.card)
        assertTrue(d.notify)
        assertEquals(Why.CARD, d.why)
    }

    @Test
    fun `a second kill after the first was notified shows the card only`() {
        val state = State(lastNotifiedAt = now - 2 * day)
        val d = decide(kills(hour, 2 * day), state)
        assertEquals(Variant.PHONE_CLOSED, d.card)
        assertFalse("no nagging", d.notify)
    }

    @Test
    fun `a dismissed card shows again on a newer kill`() {
        val state = State(cardDismissedAt = now - 30 * 60_000L, lastNotifiedAt = now - 5 * day)
        assertNull(decide(kills(hour), state).card)
        assertEquals(Why.DISMISSED, decide(kills(hour), state).why)
        assertEquals(Variant.PHONE_CLOSED, decide(kills(10 * 60_000L, hour), state).card)
    }

    @Test
    fun `an old first sight is history, not news, for the notification`() {
        val d = decide(kills(5 * day))
        assertEquals("the card still shows the story", Variant.PHONE_CLOSED, d.card)
        assertFalse(d.notify)
        assertNull("beyond 14 days nothing shows", decide(kills(20 * day)).card)
        assertEquals(Why.OLD, decide(kills(20 * day)).why)
    }

    @Test
    fun `the master switch off shows nothing`() {
        val d = decide(kills(hour), on = false)
        assertNull(d.card)
        assertFalse(d.notify)
        assertEquals(Why.MASTER_OFF, d.why)
    }

    @Test
    fun `no kills is no card`() {
        assertEquals(Why.NO_KILL, decide(emptyList()).why)
        assertNull(decide(emptyList()).card)
    }

    @Test
    fun `a kill after the user opened the phone's screen is the closed-again card`() {
        val state = State(screenOpenedAt = now - 3 * day, lastNotifiedAt = now - 4 * day)
        assertEquals(Variant.CLOSED_AGAIN, decide(kills(hour), state).card)
    }

    @Test
    fun `seven days after the tap with no kill the setting is held and the card retires`() {
        val state = State(screenOpenedAt = now - 8 * day, lastNotifiedAt = now - 9 * day)
        val d = decide(emptyList(), state)
        assertTrue(d.heldNow)
        assertEquals(Why.HELD_NOW, d.why)
        assertFalse("not held yet at six days", decide(emptyList(), State(screenOpenedAt = now - 6 * day)).heldNow)
        assertFalse("already held: not stamped again", decide(emptyList(), state.copy(heldSince = now - day)).heldNow)
    }

    @Test
    fun `a kill from before the held spell stays quiet and a kill after it is news again with a notification`() {
        val held = State(screenOpenedAt = now - 20 * day, heldSince = now - 5 * day, lastNotifiedAt = now - 30 * day)
        val before = decide(listOf(OemKillNotice.Kill(now - 6 * day, com.baba.callvault.system.health.OemKillText.ExitCause.OemAuto(OemKillText.Maker.HONOR_HUAWEI, OemKillText.Feature.SMART_CLEAN), 125, false)), held)
        assertNull(before.card)
        assertEquals(Why.HELD, before.why)
        val after = decide(kills(hour), held)
        assertEquals(Variant.CLOSED_AGAIN, after.card)
        assertTrue("the first kill after a held spell is told once more", after.notify)
    }

    @Test
    fun `only the first kill after a held spell is told again`() {
        val told = State(screenOpenedAt = now - 40 * day, heldSince = now - 20 * day, lastNotifiedAt = now - 9 * day)
        assertFalse("a notification already went out after the held spell", decide(kills(hour), told).notify)
    }

    @Test
    fun `a notification is spaced at least 7 days apart`() {
        val held = State(screenOpenedAt = now - 20 * day, heldSince = now - 5 * day, lastNotifiedAt = now - 3 * day)
        assertFalse(decide(kills(hour), held).notify)
    }

    @Test
    fun `the day cap is told, never a silent stop`() {
        val seven = kills(1 * hour, 2 * hour, 3 * hour, 4 * hour, 5 * hour, 6 * hour, 7 * hour)
        val d = decide(seven, State(lastNotifiedAt = now - 10 * day, cardDismissedAt = now - 8 * hour))
        assertEquals(Variant.CAPPED, d.card)
        assertTrue("capped is news even when an earlier kill was notified", d.notify)
        assertEquals(Variant.PHONE_CLOSED, decide(kills(1 * hour, 2 * hour, 3 * hour, 4 * hour, 5 * hour, 6 * hour)).card)
    }

    @Test
    fun `the cap number is the recorder's`() {
        assertEquals(StoppedReturnPolicy.MAX_RETURNS_PER_DAY, OemKillNotice.RETURNS_PER_DAY)
    }

    @Test
    fun `a notification is not posted twice for one kill`() {
        val state = State(lastNotifiedAt = now - 30 * 60_000L)
        assertFalse(decide(kills(hour), state).notify)
    }
}
