/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.VoipCallCandidates.RawCap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522 round 3b: the act's re-assert waits 1.5 s at most; a fresh confirmation lets the re-open go ahead. */
class A11yActLimitTest {
    private class Fake : A11yUidAccess {
        @Volatile var gate: CountDownLatch? = null
        var list = listOf(10320)
        val events = mutableListOf<String>()
        override fun readDump(): String {
            events += "read"
            gate?.await(10, TimeUnit.SECONDS)
            return "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n")
        }
        override fun write(uids: List<Int>): Int { events += "write"; list = uids; return 0 }
    }

    @Test fun expiredMissingSelfReopensWithinTwoReads() {
        var now = 0L
        val f = Fake()
        val hold = A11yHold(f, { now })
        val kit = NearGuardKit(
            hold, { listOf(RawCap(10500, 1, now > 0, true)) }, { 10500 }, { false },
            { f.events += "release" }, { f.events += "reopen"; true }, { f.events += "gave up" },
        )
        hold.begin()
        kit.near.tick(now) { null }
        now = 6_000L
        assertEquals(false, hold.confirmedWithin(5_000L))
        f.list = listOf(10501)
        f.events.clear()
        assertTrue(kit.near.tick(now) { null })
        assertEquals(listOf("release", "read", "write", "read", "reopen"), f.events)
        assertEquals(listOf(10501, 2000), f.list)
        assertTrue(hold.confirmedWithin(0L))
        assertEquals(false, kit.guard.isGivenUp)
    }

    @Test fun `a list job blocked for seconds delays the re-open by 1_5 s at most when the confirmation is fresh`() {
        val f = Fake(); val worker = A11yWorker()
        var reopenedAtMs = -1L
        var silencedNow = false
        val hold = A11yHold(f, { System.nanoTime() / 1_000_000L }, 1_500L, worker::post)
        val kit = NearGuardKit(hold, { listOf(RawCap(10500, 1, silencedNow, true)) }, { 10500 }, { false }, {}, { reopenedAtMs = System.nanoTime() / 1_000_000L; true }, {})
        try {
            hold.begin()
            kit.near.tick(0) { null } // the call app's capture appears: its list check runs and confirms before the list job below blocks
            Thread.sleep(100)
            silencedNow = true // same source, now silenced: the guard's own evidence, not a new capture
            val gate = CountDownLatch(1); f.gate = gate
            hold.confirmOn(A11yWord.NEAR_SILENCED) // a list job now blocks in its read
            Thread.sleep(100)
            val start = System.nanoTime() / 1_000_000L
            assertTrue(kit.near.tick(1_000) { null })
            assertTrue("re-open took ${reopenedAtMs - start} ms", reopenedAtMs >= 0 && reopenedAtMs - start < 1_900)
            assertEquals(false, kit.guard.isGivenUp)
            gate.countDown()
        } finally { f.gate?.countDown(); worker.shutdown() }
    }
}
