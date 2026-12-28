/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.templates.MiscLines
import com.baba.callvault.services.recording.handoff.AudioHandoffNative
import com.baba.callvault.services.recording.handoff.HandoffCallEnd

/**
 * Review C33, engine half: a resilient recording that ends early mid-call stops being reported as recording, and the
 * service is told at once, so it neither keeps saying "recording" nor counts the short file as Verified.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffEngineEndedTest {

    private fun liveEngine() = AudioRecordingEngine().apply {
        setCaptureModesForTest(daemon = false, handoff = true)
        setHandoffRecordingForTest(true)
    }

    @Test
    fun `an early end clears the recording flag and tells the service once with the line`() {
        val engine = liveEngine()
        val told = mutableListOf<String>()
        val stalledLine = SafeLine.of(MiscLines.HO_END_OF_CALL, Arg.code(AudioHandoffNative.DrainExit.STALLED), Arg.code(HandoffCallEnd.Verdict.CALL_UP))
        engine.onHandoffCaptureEnded = { told += it.render() }

        engine.handoffCaptureEnded(stalledLine)
        engine.handoffCaptureEnded(SafeLine.of(MiscLines.WORD_OTHER))

        assertFalse(engine.handoffRecording)
        assertEquals(listOf(stalledLine.render()), told)
    }

    private fun linkedBinder(recipient: io.mockk.CapturingSlot<android.os.IBinder.DeathRecipient>): android.os.IBinder = io.mockk.mockk(relaxed = true) {
        io.mockk.every { linkToDeath(capture(recipient), any()) } returns Unit
        io.mockk.every { isBinderAlive } returns true
    }

    @Test
    fun `685 a recorder helper that dies during a live handoff is a death the recording survived read at release`() {
        val engine = liveEngine()
        val recipient = io.mockk.slot<android.os.IBinder.DeathRecipient>()
        engine.helperWatch.armHandoff(linkedBinder(recipient))
        recipient.captured.binderDied()

        runCatching { engine.release() } // only its first step matters here: the watch is read before the capture is stopped

        assertEquals(com.baba.callvault.services.recording.verdict.HelperDeath.HANDOFF_CONTINUED, engine.helperWatch.death)
    }

    @Test
    fun `685 an early end of the handoff capture stops the helper watch`() {
        val engine = liveEngine()
        val recipient = io.mockk.slot<android.os.IBinder.DeathRecipient>()
        val binder = linkedBinder(recipient)
        engine.helperWatch.armHandoff(binder)

        engine.handoffCaptureEnded(SafeLine.of(MiscLines.WORD_OTHER))
        recipient.captured.binderDied()

        io.mockk.verify { binder.unlinkToDeath(recipient.captured, any()) }
        assertNull(engine.helperWatch.finish(com.baba.callvault.utils.safelog.templates.CallEndLines.CAPTURE_PATH_HANDOFF))
    }

    @Test
    fun `an end after the engine stopped caring is not reported`() {
        val engine = AudioRecordingEngine().apply { setCaptureModesForTest(daemon = false, handoff = true) }
        val told = mutableListOf<String>()
        engine.onHandoffCaptureEnded = { told += it.render() }

        engine.handoffCaptureEnded(SafeLine.of(MiscLines.WORD_OTHER))

        assertTrue(told.isEmpty())
    }

    @Test
    fun `a service listener that throws cannot break the engine`() {
        val engine = liveEngine()
        engine.onHandoffCaptureEnded = { throw IllegalStateException("service gone") }

        engine.handoffCaptureEnded(SafeLine.of(MiscLines.WORD_OTHER))

        assertFalse(engine.handoffRecording)
    }

    @Test
    fun `an end reported while the release is still waiting for the encoder is a hang-up, not an early end`() {
        val engine = liveEngine()
        val told = mutableListOf<String>()
        engine.onHandoffCaptureEnded = { told += it.render() }
        val latch = java.util.concurrent.CountDownLatch(1)
        val encoder = Thread { latch.await() }.apply { isDaemon = true; start() }
        com.baba.callvault.services.recording.handoff.HandoffReceiver.begin(
            com.baba.callvault.services.recording.handoff.HandoffReceiver.Target(java.io.FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true),
        )
        com.baba.callvault.services.recording.handoff.HandoffReceiver.setEncodeThreadForTest(encoder)
        val releaser = Thread { engine.release() }.apply { start() }
        val deadline = System.currentTimeMillis() + 3_000
        while (com.baba.callvault.services.recording.handoff.HandoffReceiver.isStopping.not() && System.currentTimeMillis() < deadline) Thread.sleep(5)

        engine.handoffCaptureEnded(SafeLine.of(MiscLines.WORD_OTHER))

        latch.countDown()
        releaser.join()
        com.baba.callvault.services.recording.handoff.HandoffReceiver.setEncodeThreadForTest(null)
        com.baba.callvault.services.recording.handoff.HandoffReceiver.abort()
        assertTrue(told.toString(), told.isEmpty())
    }

    /**
     * A release whose encoder is still writing. When [latch] opens the encoder ends and returns its own word on the file
     * (BabApps #432, §2b): [confirmed] = EOS reached and the trailer written.
     */
    private fun releaseWithEncoder(latch: java.util.concurrent.CountDownLatch, confirmed: Boolean = true): AudioRecordingEngine {
        val engine = liveEngine()
        val task = java.util.concurrent.FutureTask {
            latch.await()
            com.baba.callvault.services.recording.handoff.HandoffEncoder.Result(
                null, com.baba.callvault.server.encoder.EncoderPump.End(eosReached = confirmed, muxStopOk = confirmed, wedged = false), 1f,
            )
        }
        val encoder = Thread(task).apply { isDaemon = true; start() }
        com.baba.callvault.services.recording.handoff.HandoffReceiver.begin(
            com.baba.callvault.services.recording.handoff.HandoffReceiver.Target(java.io.FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true),
        )
        com.baba.callvault.services.recording.handoff.HandoffReceiver.setEncodeThreadForTest(encoder)
        com.baba.callvault.services.recording.handoff.HandoffReceiver.setEncodeTaskForTest(task)
        engine.handoffStopJoinMs = 20
        assertTrue("release still returns promptly", engine.release())
        return engine
    }

    @Test
    fun `a slow encoder does not block the call end, and the file is finished and published once it is done`() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = releaseWithEncoder(latch)
        assertTrue("the release is waiting for the encoder in the background", engine.isFinishingLate)

        latch.countDown()
        val finishedInTime = engine.completeLateFinish(waitMs = 5_000)

        assertTrue(finishedInTime)
        assertFalse(engine.isFinishingLate)
    }

    @Test
    fun `an encoder that never finishes is given up on after the bound, and said`() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = releaseWithEncoder(latch)

        val finishedInTime = engine.completeLateFinish(waitMs = 50)
        latch.countDown()

        assertFalse(finishedInTime)
        assertFalse(engine.isFinishingLate)
    }

    @Test
    fun `a discard whose stop was not confirmed keeps saying it is recording`() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = liveEngine()
        val encoder = Thread { latch.await() }.apply { isDaemon = true; start() }
        com.baba.callvault.services.recording.handoff.HandoffReceiver.begin(
            com.baba.callvault.services.recording.handoff.HandoffReceiver.Target(java.io.FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true),
        )
        com.baba.callvault.services.recording.handoff.HandoffReceiver.setEncodeThreadForTest(encoder)
        engine.handoffStopJoinMs = 20

        val stopped = engine.release(discard = true)
        latch.countDown()

        assertFalse("the capture may still be writing", stopped)
        assertTrue("the engine is still recording as far as the notices go", engine.handoffRecording)
    }

    @Test
    fun `an interrupted wait for the late encoder closes nothing and leaves the file for the rescue`() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = releaseWithEncoder(latch)

        Thread.currentThread().interrupt()
        val finished = engine.completeLateFinish(waitMs = 5_000)
        val stillInterrupted = Thread.interrupted() // also clears the flag for the next test
        latch.countDown()

        assertFalse(finished)
        assertTrue("the interrupt is passed on", stillInterrupted)
        assertTrue("the encoder may still be writing: nothing was closed or published", engine.isFinishingLate)
    }

    @Test
    fun `an encoder that never finished and left a file that does not open is a failed recording whose raw file is kept`() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = releaseWithEncoder(latch)
        var probed = 0
        engine.lateFileProbe = { probed++; false }

        val finished = engine.completeLateFinish(waitMs = 50)
        latch.countDown()

        assertFalse(finished)
        assertEquals(1, probed)
        assertEquals(AudioRecordingEngine.LateOutcome.FAILED_RAW_KEPT, engine.lateOutcome)
    }

    @Test
    fun `an encoder that never finished but left a file that opens is published as usual`() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = releaseWithEncoder(latch)
        engine.lateFileProbe = { true }

        engine.completeLateFinish(waitMs = 50)
        latch.countDown()

        assertEquals(AudioRecordingEngine.LateOutcome.PUBLISHED, engine.lateOutcome)
    }

    @Test
    fun `an encoder that ended without confirming its file is probed, and a file that opens is UNFINALISED, never FINALISED`() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = releaseWithEncoder(latch, confirmed = false)
        var probed = false
        engine.lateFileProbe = { probed = true; true }

        latch.countDown()
        assertFalse(engine.completeLateFinish(waitMs = 5_000))
        assertTrue(probed)
        assertEquals(AudioRecordingEngine.LateOutcome.PUBLISHED, engine.lateOutcome)
        assertEquals(com.baba.callvault.services.recording.verdict.FinishState.UNFINALISED, engine.finishState)
    }

    @Test
    fun `an encoder that finished is published without probing the file`() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = releaseWithEncoder(latch)
        engine.lateFileProbe = { throw AssertionError("must not probe a finished file") }

        latch.countDown()
        assertTrue(engine.completeLateFinish(waitMs = 5_000))
        assertEquals(AudioRecordingEngine.LateOutcome.PUBLISHED, engine.lateOutcome)
    }

    @Test
    fun `the staged file stays registered as live until it has been checked and moved or published`() {
        val staged = java.io.File.createTempFile("rec_stage_", ".tmp")
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = liveEngine()
        engine.setStagingFileForTest(staged)
        val encoder = Thread { latch.await() }.apply { isDaemon = true; start() }
        com.baba.callvault.services.recording.handoff.HandoffReceiver.begin(
            com.baba.callvault.services.recording.handoff.HandoffReceiver.Target(java.io.FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true),
        )
        com.baba.callvault.services.recording.handoff.HandoffReceiver.setEncodeThreadForTest(encoder)
        engine.handoffStopJoinMs = 20
        engine.release()
        var liveDuringProbe: Boolean? = null
        engine.lateFileProbe = { liveDuringProbe = com.baba.callvault.system.storage.LiveStagingFiles.isLive(staged); true }

        engine.completeLateFinish(waitMs = 50)
        latch.countDown()

        assertEquals("the rescue must not see it while it is checked", true, liveDuringProbe)
        assertFalse("and it is released afterwards", com.baba.callvault.system.storage.LiveStagingFiles.isLive(staged))
        staged.delete()
    }

    @Test
    fun `when the raw file cannot be moved it stays registered as live so no sweep touches it`() {
        val staged = java.io.File.createTempFile("rec_stage_", ".tmp")
        val latch = java.util.concurrent.CountDownLatch(1)
        val engine = liveEngine()
        engine.setStagingFileForTest(staged)
        engine.setAppContextForTest(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val encoder = Thread { latch.await() }.apply { isDaemon = true; start() }
        com.baba.callvault.services.recording.handoff.HandoffReceiver.begin(
            com.baba.callvault.services.recording.handoff.HandoffReceiver.Target(java.io.FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true),
        )
        com.baba.callvault.services.recording.handoff.HandoffReceiver.setEncodeThreadForTest(encoder)
        engine.handoffStopJoinMs = 20
        engine.release()
        engine.lateFileProbe = { false }
        engine.rawFileMover = { _, _ -> false }

        engine.completeLateFinish(waitMs = 50)
        latch.countDown()

        assertEquals(AudioRecordingEngine.LateOutcome.FAILED_RAW_KEPT, engine.lateOutcome)
        assertTrue("never left for a sweep", com.baba.callvault.system.storage.LiveStagingFiles.isLive(staged))
        com.baba.callvault.system.storage.LiveStagingFiles.release(staged)
        staged.delete()
    }

    private fun stagedWithNote(): java.io.File = java.io.File.createTempFile("rec_stage_", ".tmp").also {
        it.writeBytes(ByteArray(64) { 1 })
        com.baba.callvault.system.storage.SafHelper.writeStagingNote(it, "content://tree/f", "call.m4a", "audio/mp4a-latm", nowMs = 1_000_000L)
    }

    @Test
    fun `a session the heal stopped and marked for the rescue is not discarded or published by the release (#403)`() {
        val staged = stagedWithNote()
        com.baba.callvault.system.storage.StagingNote.markOrphanStop(staged, com.baba.callvault.system.storage.OrphanStop.CALL_ENDED, 10, durable = false)
        val engine = liveEngine()
        engine.setStagingFileForTest(staged)
        engine.setAppContextForTest(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        engine.release(discard = true)
        assertTrue("the rescue's file is still there", staged.exists())
        assertTrue("and so is its note", com.baba.callvault.system.storage.StagingNote.fileFor(staged).exists())
        assertTrue("the service is told the call has a file the rescue publishes", engine.rescueHasFile)
        assertFalse("and it is not an empty capture", engine.capturedNothing)
        assertFalse("nor a waiting recording", engine.waitingEmpty)
        val plan = NoFileReport.plan(engine.capturedNothing, false, 60_000L, engine.rescueHasFile)
        assertTrue("so the finish path owns it to the rescue and posts no notice", plan.rescueOwns && !plan.notify && !plan.recordHealth)
        staged.delete(); com.baba.callvault.system.storage.StagingNote.fileFor(staged).delete()
    }

    @Test
    fun `an unmarked staged file is still discarded by a discarding release`() {
        val staged = stagedWithNote()
        val engine = liveEngine()
        engine.setStagingFileForTest(staged)
        engine.release(discard = true)
        assertFalse("the ordinary discard is unchanged", staged.exists())
        assertFalse(engine.rescueHasFile)
        com.baba.callvault.system.storage.StagingNote.fileFor(staged).delete()
    }
}
