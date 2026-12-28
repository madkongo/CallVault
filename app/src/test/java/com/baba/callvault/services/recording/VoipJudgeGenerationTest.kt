/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #579 round 3, T4: the answer of a lookup belongs to the candidate that asked, and to the audio it read. A guard that is
 * a text scan can be edited out without a test noticing, so these two drive the real detector and look at what it does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeGenerationTest : VoipJudgeRigBase() {

    private val firstLookupDone = CountDownLatch(1)
    private val dumpNumber = AtomicInteger(0)

    /** The first dump waits on [release] (and says it is held), then lists the app as a start; every later dump is blind (no voice recording). */
    private fun hostHoldingTheFirstLookup() = host(live = { oldRecorderLive }, dump = {
        if (dumpNumber.incrementAndGet() == 1) {
            held.set(true)
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
            held.set(false)
            firstLookupDone.countDown()
            lineDump
        } else blindDump
    })

    @Test
    fun `T4 a, the answer of a lookup of a pair that ended is dropped, even when it says start`() {
        hostHoldingTheFirstLookup()
        startDetector()
        players(1); recordings(10)
        run(20_000, stepMs = 250) { held.get() }
        assertTrue("candidate A's lookup is running and held: ${log()}", held.get())
        players(); recordings()                         // the pair ends: candidate A is gone
        run(2_000, stepMs = 250)
        players(2); recordings(11)                      // and re-forms as candidate B, with other players and another session
        run(6_000, stepMs = 250)                        // B's judge finds the lookup slot taken
        assertFalse("nothing may start while A's answer is not yet in: ${log()}", detected())
        release.countDown()                             // A's lookup ends with the answer that says START
        assertTrue(firstLookupDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
        run(15_000, stepMs = 250)
        assertFalse("A's answer was for a candidate that ended: it must not start B. Log:\n${log()}", detected())
        assertTrue("B's own judge ran and found a blind dump: ${dumpNumber.get()}", dumpNumber.get() >= 2)
        assertTrue("the drop is said in the always-on log:\n${log()}", log().contains("dropped: its candidate ended"))
    }

    @Test
    fun `T4 b, an answer read while the call audio changed is rejected before admission`() {
        hostHoldingTheFirstLookup()
        startDetector()
        players(1); recordings(10)
        run(20_000, stepMs = 250) { held.get() }
        assertTrue(held.get())
        val readFor = VoipJudgeHistory.state.sig.value
        players(1, 2)                                   // a new player while the lookup is out: same candidate, the signature moved
        run(500, stepMs = 100)
        release.countDown()
        assertTrue(firstLookupDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
        run(300, stepMs = 100)                          // A's answer is processed; the next judge is a second away
        assertFalse(diag(), detected())
        assertFalse("the answer of the audio that was read is not in the memo: ${VoipJudgeHistory.state.memo.keys}", VoipJudgeHistory.state.memo.containsKey(readFor))
        assertEquals(emptyMap<String, String>(), VoipJudgeHistory.state.memo)
        assertTrue("the unstable read is said:\n${log()}", log().contains("call audio changed while the owners were read"))
    }
}
