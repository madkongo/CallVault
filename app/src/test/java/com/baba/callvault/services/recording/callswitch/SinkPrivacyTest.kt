/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.services.recording.callswitch.SinkPrivacyGuard.CloseReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D3 (BabApps #393, R1-M3 + F3): no foreign audio reaches the file. A tagged sample (FOREIGN) stands for another app's call audio; the sink's
 * real carrier audio is CARRIER. The tests drive a 20 ms timeline through the real hold and guard, and look only at what is COMMITTED.
 */
class SinkPrivacyTest {
    private val carrier = CarrierUidSet.build(1000, 1001, null, emptySet())
    private val slot = 20L

    private class Rig(carrier: CarrierUidSet) {
        val hold = FarSinkHold()
        var sinkClosed: CloseReason? = null
        val guard = SinkPrivacyGuard(carrier, hold) { sinkClosed = it }
        val committed = ArrayList<FarSlot>()
        fun drain(now: Long) { committed += hold.releasable(now) }
        fun committedSamples(): List<Short> = committed.flatMap { it.samples.toList() }
    }

    /**
     * Runs [totalMs] of audio. [foreignFrom]: the sink carries FOREIGN samples from then on (and a foreign player is live from then on).
     * Player reads start every [pollMs] (+[firstPollAt]) and answer after [readLatencyMs]; [readFails] makes every read from [failFrom] fail.
     */
    private fun run(
        rig: Rig, totalMs: Long, foreignFrom: Long? = null, pollMs: Long = 1_000, firstPollAt: Long = 0, readLatencyMs: Long = 100,
        failFrom: Long? = null, stallReadsFrom: Long? = null, foreignUntil: Long? = null,
    ) {
        var nextPoll = firstPollAt
        var pending: Triple<Long, Long, List<Int>?>? = null // (readStart, answerAt, uids)
        var t = 0L
        while (t < totalMs) {
            val foreignNow = foreignFrom != null && t >= foreignFrom && (foreignUntil == null || t < foreignUntil)
            val tag = if (foreignNow) FOREIGN else CARRIER
            rig.hold.hold(t, ShortArray(10) { tag })
            // a read begins
            if (t >= nextPoll && pending == null && (stallReadsFrom == null || t < stallReadsFrom)) {
                val live = if (foreignNow) listOf(1000, 10123) else listOf(1000)
                pending = Triple(t, t + readLatencyMs, if (failFrom != null && t >= failFrom) null else live)
                nextPoll += pollMs
            }
            val p = pending
            if (p != null && t >= p.second) { rig.guard.onPoll(p.first, p.third); pending = null }
            t += slot
            rig.drain(t)
        }
    }

    @Test fun `carrier audio is committed after the hold and a clean read, not before`() {
        val rig = Rig(carrier)
        run(rig, 5_000)
        assertTrue(rig.committed.isNotEmpty())
        assertTrue("every committed sample is the carrier's", rig.committedSamples().all { it == CARRIER })
        assertTrue("nothing is committed before the hold has passed", rig.committed.all { !it.zeroed })
        assertEquals(null, rig.sinkClosed)
    }

    @Test fun `a slot is not committed until a read that started after it has come back clean`() {
        val hold = FarSinkHold()
        hold.hold(0, ShortArray(4) { CARRIER })
        assertTrue("held: too young", hold.releasable(500).isEmpty())
        assertTrue("held: old enough but no read started after the slot", hold.releasable(2_000).isEmpty())
        hold.noteCleanRead(10) // started before the slot ended (0 + 20)
        assertTrue(hold.releasable(2_000).isEmpty())
        hold.noteCleanRead(20)
        assertEquals(1, hold.releasable(2_000).size)
    }

    @Test fun `a foreign player appearing mid window puts none of its samples in the output`() {
        // Every phase of the poll against the foreign start, so no timing leaves a gap (the property behind the 1.2 s hold).
        for (foreignFrom in 100L..2_100L step 40L) {
            val rig = Rig(carrier)
            run(rig, 6_000, foreignFrom = foreignFrom, firstPollAt = 0)
            assertFalse("foreign from $foreignFrom: a foreign sample was committed", rig.committedSamples().contains(FOREIGN))
            assertEquals("foreign from $foreignFrom: the sink was closed", CloseReason.FOREIGN_PLAYER, rig.sinkClosed)
        }
    }

    @Test fun `the same holds with a slow read and a late poll phase`() {
        for (phase in 0L..900L step 100L) {
            val rig = Rig(carrier)
            run(rig, 6_000, foreignFrom = 1_500, firstPollAt = phase, readLatencyMs = SwitchThresholds.PLAYER_READ_BOUND_MS)
            assertFalse("poll phase $phase", rig.committedSamples().contains(FOREIGN))
        }
    }

    @Test fun `the zeroed slots keep the far channel's timeline whole`() {
        val rig = Rig(carrier)
        run(rig, 6_000, foreignFrom = 2_000)
        val times = rig.committed.map { it.atMs }
        assertEquals("every slot up to the close is accounted for, in order", times.sorted(), times)
        assertTrue(rig.committed.any { it.zeroed })
        assertTrue(rig.committed.filter { it.zeroed }.all { s -> s.samples.all { it == 0.toShort() } })
    }

    @Test fun `a player uid read that fails closes the sink and zeroes the window`() {
        val rig = Rig(carrier)
        run(rig, 5_000, failFrom = 2_000)
        assertEquals(CloseReason.UID_READ_FAILED, rig.sinkClosed)
        assertTrue(rig.hold.closed)
        assertFalse("a slot held when the read failed is committed only as zeros", rig.committed.any { it.atMs >= 1_800 && !it.zeroed })
    }

    @Test fun `a stalled reader never lets a held slot out raw`() {
        val rig = Rig(carrier)
        run(rig, 8_000, stallReadsFrom = 2_000, firstPollAt = 0)
        val late = rig.committed.filter { it.atMs >= 1_000 }
        assertTrue(late.isNotEmpty())
        assertTrue("a slot no clean read covered is zeroed after the cap", late.filter { it.atMs >= 2_000 }.all { it.zeroed })
    }

    @Test fun `at the end of the call the covered tail leaves raw and the uncovered tail leaves zeroed`() {
        val hold = FarSinkHold()
        hold.hold(0, ShortArray(4) { CARRIER }); hold.hold(20, ShortArray(4) { CARRIER })
        hold.noteCleanRead(20) // covers the slot at 0 only
        val out = hold.finish()
        assertEquals(listOf(false, true), out.map { it.zeroed })
        assertTrue(out[1].samples.all { it == 0.toShort() })
        assertEquals(0, hold.heldCount)
    }

    @Test fun `after the close nothing more is accepted from the sink`() {
        val rig = Rig(carrier)
        rig.guard.onPoll(0, listOf(10123))
        assertFalse(rig.hold.hold(100, ShortArray(4) { FOREIGN }))
        assertEquals(0, rig.hold.heldCount)
    }

    @Test fun `the sink is closed once, whatever follows`() {
        var closes = 0
        val hold = FarSinkHold()
        val guard = SinkPrivacyGuard(carrier, hold) { closes++ }
        guard.onPoll(0, listOf(10123)); guard.onPoll(1_000, null); guard.onCallEnded()
        assertEquals(1, closes)
        assertEquals(CloseReason.FOREIGN_PLAYER, guard.reason)
    }

    @Test fun `the end of the managed call closes the sink and zeroes what is held`() {
        val rig = Rig(carrier)
        rig.hold.hold(0, ShortArray(4) { CARRIER })
        rig.guard.onCallEnded()
        assertEquals(CloseReason.CALL_ENDED, rig.sinkClosed)
        assertTrue(rig.hold.releasable(0).all { it.zeroed })
    }

    @Test fun `an unlisted track with no outside player is fine (the Fold2 case)`() {
        val rig = Rig(carrier)
        rig.hold.hold(0, ShortArray(4) { CARRIER })
        rig.guard.onPoll(20, emptyList())
        assertEquals(null, rig.sinkClosed)
        assertEquals(1, rig.hold.releasable(2_000).size)
    }

    @Test fun `with app call recording off the same rule holds (the hold does not ask the setting)`() {
        // The class has no input for the app-call setting: a foreign player is foreign whatever that setting says.
        val rig = Rig(carrier)
        run(rig, 4_000, foreignFrom = 500)
        assertFalse(rig.committedSamples().contains(FOREIGN))
    }

    companion object {
        const val CARRIER: Short = 1111
        const val FOREIGN: Short = 7777
    }

    @Test fun `a foreign player of 300 ms between two checks leaves no sample in the output at every poll phase`() {
        // The coordinator's decision (2026-12-03): prevention. The poll is the thresholds' own value (not a test constant), so a longer poll fails here.
        val poll = SwitchThresholds.PLAYER_POLL_MS
        for (phase in 0L until poll step 20L) {
            val rig = Rig(carrier)
            // the foreign player starts just after one check began and ends before the next begins: the narrowest gap a poll can leave
            val from = 1_500L + phase
            run(rig, 6_000, foreignFrom = from, foreignUntil = from + 300, pollMs = poll, firstPollAt = phase, readLatencyMs = SwitchThresholds.PLAYER_READ_BOUND_MS)
            assertFalse("phase $phase: foreign audio was committed", rig.committedSamples().contains(FOREIGN))
        }
    }

    @Test fun `the poll is at most 200 ms and the hold is longer than the poll plus the read`() {
        assertTrue(SwitchThresholds.PLAYER_POLL_MS <= 200L)
        assertTrue(SwitchThresholds.FAR_HOLD_MS > SwitchThresholds.PLAYER_POLL_MS + SwitchThresholds.PLAYER_READ_BOUND_MS)
    }
}
