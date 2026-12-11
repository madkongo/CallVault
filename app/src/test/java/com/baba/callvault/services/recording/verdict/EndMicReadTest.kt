/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.system.health.MicPrivacy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import kotlinx.coroutines.launch
import org.junit.Test

/**
 * BabApps #432, round 6: the end-of-call Microphone read starts AT capture end, in parallel, and its result joins the verdict later.
 * Not finished, failed or cancelled is NO reading (never "allowed"); a reading is stamped when it returns.
 */
class EndMicReadTest {

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
    private val launcher: (suspend kotlinx.coroutines.CoroutineScope.() -> Unit) -> kotlinx.coroutines.Job = { block -> scope.launch(block = block) }

    private val loud = 3_000

    private fun levels(vararg segs: Triple<Int, Int, Int>): com.baba.callvault.server.CaptureLevels {
        val b = CaptureLevelTrack.Builder(2)
        for ((tenths, near, far) in segs) repeat(tenths) { b.add(intArrayOf(near, far)) }
        val t = b.build()
        return com.baba.callvault.server.CaptureLevels(2, t.millis, loud, loud, track = t)
    }

    @Test
    fun `a read that finishes is returned with the time it was taken`() {
        val clock = AtomicLong(1_000L)
        val job = EndMicRead.start(launcher, { clock.addAndGet(300L); MicPrivacy.State.BLOCKED }, { clock.get() })
        val taken = job.await(2_000L)
        assertNotNull(taken)
        assertEquals(MicPrivacy.State.BLOCKED, taken!!.state)
        assertEquals(1_300L, taken.takenAtElapsedMs)
    }

    @Test
    fun `a read that has not finished in time is no reading, never allowed`() {
        val gate = CountDownLatch(1)
        val job = EndMicRead.start(launcher, { gate.await(); MicPrivacy.State.ALLOWED }, { 0L })
        assertNull(job.await(100L))
        gate.countDown()
    }

    @Test
    fun `a read that failed or threw is no reading`() {
        assertNull(EndMicRead.start(launcher, { null }, { 0L }).await(1_000L)?.state)
        assertNull(EndMicRead.start(launcher, { throw IllegalStateException("shell") }, { 0L }).await(1_000L))
    }

    @Test
    fun `a slow publish on an app call with the toggle switched off 20 s in and left off still names the cause`() {
        // The read starts at the capture end and is taken 0.4 s after it; the publish then takes 7 s. Joining later changes nothing.
        val clock = AtomicLong(500_000L)
        val endedAt = clock.get()
        val taken400 = CountDownLatch(1)
        val job = EndMicRead.start(launcher, { clock.addAndGet(400L); taken400.countDown(); MicPrivacy.State.BLOCKED }, { clock.get() })
        taken400.await()
        Thread.sleep(50)
        clock.addAndGet(7_000L) // the publish and the catalogue step, long after the read was taken
        val taken = job.await(2_000L)!!
        val ev = AppCallEvidence(levels(Triple(200, loud, loud), Triple(100, 0, loud)), connection = Connection.Yes(0L), finish = FinishState.FINALISED)
            .withMicReading(taken.state, endMs = 30_000L, ageAfterEndMs = taken.takenAtElapsedMs - endedAt)
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT_MIC_OFF), CallVerdict.judge(AppCallVerdict.facts(400_000L, false, true, ev)))
    }

    @Test
    fun `a reading that returns more than 3 s after the capture end is dropped, and the drop is described`() {
        val clock = AtomicLong(0L)
        val job = EndMicRead.start(launcher, { clock.addAndGet(5_000L); MicPrivacy.State.BLOCKED }, { clock.get() })
        val taken = job.await(2_000L)!!
        assertEquals(5_000L, taken.takenAtElapsedMs)
        val dropped = AppCallEvidence(levels(Triple(300, 0, loud)), connection = Connection.Yes(0L), finish = FinishState.FINALISED)
            .withMicReading(taken.state, 30_000L, ageAfterEndMs = taken.takenAtElapsedMs - 0L)
        assertEquals(0, dropped.micReads)
        assertEquals("mic_read=dropped(age_ms=5000)", EndMicRead.describe(taken, endedAtElapsedMs = 0L).toString())
        assertEquals("mic_read=ok(age_ms=800)", EndMicRead.describe(TakenReading(MicPrivacy.State.ALLOWED, 800L), endedAtElapsedMs = 0L).toString())
        assertEquals("mic_read=none", EndMicRead.describe(null, endedAtElapsedMs = 0L).toString())
    }
}
