/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.IBinder
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.services.recording.verdict.FinishState
import com.baba.callvault.server.encoder.FinishLine.State.FINALISED
import com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #432, the engine's half of the facts: which capture path produced the file, whether the container was known to be
 * finished, and (#210) whether the recorder at release is still the one the call started on. Driven through the real
 * [AudioRecordingEngine.release] with a fake recorder binder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EngineVerdictFactsTest {

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() = RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)

    private fun binder(alive: Boolean = true): IBinder = mockk(relaxed = true) {
        every { pingBinder() } returns alive
        every { isBinderAlive } returns alive
    }

    private fun recorder(binder: IBinder, stillRecordingAfterStop: Boolean = false): IRecorderService = mockk(relaxed = true) {
        every { asBinder() } returns binder
        every { isRecording() } returns stillRecordingAfterStop
        every { captureDiagnostics() } returns ""
    }

    private fun engine(): AudioRecordingEngine = AudioRecordingEngine().apply { setCaptureModesForTest(daemon = true, handoff = false) }

    @Test
    fun `path 22, a recorder replaced during the call is a lost recorder at release, though the new one answers`() {
        val started = binder()
        val relaunched = binder()
        val e = engine().also { it.rememberStartBinderForTest(started) }
        RecorderConnection.onBinderReceived(recorder(relaunched))

        e.release()

        assertTrue(e.recorderLostAtRelease)
    }

    @Test
    fun `the recorder the call started on, still answering, is not lost`() {
        val same = binder()
        val e = engine().also { it.rememberStartBinderForTest(same) }
        RecorderConnection.onBinderReceived(recorder(same))

        e.release()

        assertFalse(e.recorderLostAtRelease)
    }

    @Test
    fun `no recorder at release is a lost recorder`() {
        val e = engine().also { it.rememberStartBinderForTest(binder()) }
        e.release()
        assertTrue(e.recorderLostAtRelease)
    }

    @Test
    fun `685 a recorder replaced during a direct call is a helper death that cut the call`() {
        val e = engine().also { it.rememberStartBinderForTest(binder()) }
        RecorderConnection.onBinderReceived(recorder(binder()))

        e.release()

        assertEquals(com.baba.callvault.services.recording.verdict.HelperDeath.DIRECT_CUT, e.helperWatch.death)
    }

    @Test
    fun `685 the recorder the direct call started on still answering is no helper death`() {
        val same = binder()
        val e = engine().also { it.rememberStartBinderForTest(same) }
        RecorderConnection.onBinderReceived(recorder(same))

        e.release()

        assertEquals(com.baba.callvault.services.recording.verdict.HelperDeath.NONE, e.helperWatch.death)
    }

    private fun finishLine(state: com.baba.callvault.server.encoder.FinishLine.State, mux: Boolean?, eos: Boolean?, id: Long = 9) =
        "route=direct\n" + com.baba.callvault.server.encoder.FinishLine.line(id, state, mux, eos)

    /** A levels line, so a test about the finish is not also a post-call decode (§2e decodes a file that came back unmeasured). */
    private fun measured(): String = com.baba.callvault.server.CaptureLevels.wireText(
        com.baba.callvault.server.CaptureLevels(2, 10_000L, 3000, 3000,
            track = com.baba.callvault.services.recording.verdict.CaptureLevelTrack.Builder(2).also { t -> repeat(100) { t.add(intArrayOf(3000, 3000)) } }.build()),
    )

    private fun recorderSaying(binder: IBinder, vararg answers: String): IRecorderService = mockk(relaxed = true) {
        every { asBinder() } returns binder
        every { isRecording() } returns false
        every { captureDiagnostics() } returnsMany answers.toList()
    }

    @Test fun releaseReadsSessionTail() {
        val b = binder()
        val read = "readErrors=5 longestRunMs=45000 lostMs=45000 unreturnedMs=1200"
        val history = com.baba.callvault.server.CaptureRecoveryLog.MARKER + "voip read faults: nearMs=45000 farMs=0"
        RecorderConnection.onBinderReceived(recorderSaying(b, measured() + "\n" + read + "\n" + finishLine(FINALISED, true, true) + history))
        val e = engine().also { it.rememberStartBinderForTest(b) }
        e.release()
        assertEquals(1200L, e.lastReadFaultMs)
    }

    @Test
    fun `a stop the recorder confirmed with mux ok and EOS is a finished container`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b, measured() + "\n" + finishLine(FINALISED, true, true)))
        val ok = engine().also { it.rememberStartBinderForTest(b) }
        ok.release()
        assertEquals(FinishState.FINALISED, ok.finishState)
        assertFalse(ok.isFinishingLate)
    }

    @Test
    fun `an older recorder that stopped and is not recording but sends no finish line is UNKNOWN, never finished`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorder(b, stillRecordingAfterStop = false))
        val e = engine().also { it.rememberStartBinderForTest(b) }
        e.release()
        assertEquals(FinishState.UNKNOWN, e.finishState)
    }

    @Test
    fun `a file the recorder is still finishing is finished late off the release, and FINALISED only on the same session's confirmed line`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b,
            finishLine(UNFINALISED, null, null), finishLine(UNFINALISED, null, null), finishLine(FINALISED, true, true)))
        val e = engine().also { it.rememberStartBinderForTest(b); it.latePollMsForTest = 1L }
        e.release()
        assertEquals(FinishState.UNFINALISED, e.finishState)
        assertTrue("the rest is waited for off the main thread", e.isFinishingLate)
        e.completeLateFinish(waitMs = 2_000L)
        assertEquals(FinishState.FINALISED, e.finishState)
        assertEquals(AudioRecordingEngine.LateOutcome.PUBLISHED, e.lateOutcome)
    }

    @Test
    fun `a late file the recorder never confirms but which opens is published as UNFINALISED, never FINALISED`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b, finishLine(UNFINALISED, null, null), finishLine(FINALISED, true, true, id = 10)))
        val e = engine().also { it.rememberStartBinderForTest(b); it.latePollMsForTest = 1L; it.lateFileProbe = { true } }
        e.release()
        e.completeLateFinish(waitMs = 50L)
        assertEquals(FinishState.UNFINALISED, e.finishState)
        assertEquals(AudioRecordingEngine.LateOutcome.PUBLISHED, e.lateOutcome)
    }

    @Test
    fun `a finished file without its tail is UNFINALISED and nothing is waited for`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b, measured() + "\n" + finishLine(FINALISED, true, false)))
        val e = engine().also { it.rememberStartBinderForTest(b) }
        e.release()
        assertEquals(FinishState.UNFINALISED, e.finishState)
        assertFalse(e.isFinishingLate)
    }

    @Test
    fun `a late poll of a recorder that is alive but does not answer ends at the deadline, probes, and is never FINALISED`() {
        val b = binder()
        var calls = 0
        val r: IRecorderService = mockk(relaxed = true) {
            every { asBinder() } returns b
            every { isRecording() } returns false
            every { captureDiagnostics() } answers {
                calls++
                if (calls == 1) finishLine(UNFINALISED, null, null) else { Thread.sleep(20_000L); finishLine(FINALISED, true, true) }
            }
        }
        RecorderConnection.onBinderReceived(r)
        val e = engine().also { it.rememberStartBinderForTest(b); it.latePollMsForTest = 1L; it.lateFileProbe = { true } }
        e.release()
        val t0 = System.nanoTime()
        e.completeLateFinish(waitMs = 3_000L)
        val ms = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("the poll is bounded: $ms ms", ms < 7_000L)
        assertEquals(FinishState.UNFINALISED, e.finishState)
    }

    @Test
    fun `a stop that never really began does not take the previous call's finished line`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b, finishLine(FINALISED, true, true, id = 4)))
        val e = engine().also { it.rememberStartBinderForTest(b); it.setStartFinishIdForTest(5L) }
        e.release()
        assertEquals(FinishState.UNKNOWN, e.finishState)
    }

    private val threadLine = com.baba.callvault.server.CaptureFaultLines.threadFailed("direct encode", "boom")

    @Test
    fun `a capture thread that died is read from the recorder's own health at release`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b, measured() + "\n" + threadLine + "\n" + finishLine(FINALISED, true, true)))
        val e = engine().also { it.rememberStartBinderForTest(b) }
        e.release()
        assertTrue(e.lastCaptureThreadDied)
    }

    @Test
    fun `another call's fault in the recovery summary does not flag this call, and the next call starts clean`() {
        val b = binder()
        val text = measured() + "\n" + finishLine(FINALISED, true, true) + com.baba.callvault.server.CaptureRecoveryLog.MARKER + threadLine
        RecorderConnection.onBinderReceived(recorderSaying(b, text))
        val e = engine().also { it.rememberStartBinderForTest(b) }
        e.release()
        assertFalse(e.lastCaptureThreadDied)
        assertFalse(engine().lastCaptureThreadDied) // call 2 gets its own engine: nothing is carried over
    }

    @Test
    fun `a release with no recorder says no fault and no read fault`() {
        val e = engine().also { it.rememberStartBinderForTest(binder()) }
        e.release()
        assertFalse(e.lastCaptureThreadDied)
        assertEquals(0L, e.lastReadFaultMs)
    }

    @Test
    fun `a thread that died while the recorder finished the file late is found on the late read`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b, finishLine(UNFINALISED, null, null), measured() + "\n" + threadLine + "\n" + finishLine(FINALISED, true, true)))
        val e = engine().also { it.rememberStartBinderForTest(b); it.latePollMsForTest = 1L }
        e.release()
        assertFalse(e.lastCaptureThreadDied)
        e.completeLateFinish(waitMs = 5_000L)
        assertTrue(e.lastCaptureThreadDied)
    }

    @Test
    fun `a dropped handoff tail reaches the facts`() {
        val e = engine()
        e.setDroppedTailMsForTest(2_500L)
        assertEquals(2_500L, e.droppedTailMs)
    }

    @Test
    fun `a capture whose start failed on both paths is final at once, and an empty file is not kept as raw audio`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b, "finish: id=5 state=FAILED mux=none eos=none"))
        val staged = java.io.File.createTempFile("rec_stage_", ".tmp")
        val e = engine().also { it.rememberStartBinderForTest(b); it.setStartFinishIdForTest(5L); it.setStagingFileForTest(staged) }
        e.release()
        val t0 = System.nanoTime()
        e.completeLateFinish(waitMs = 60_000L)
        assertTrue("no 60 s poll", (System.nanoTime() - t0) / 1_000_000L < 5_000L)
        assertTrue(e.lateOutcome != AudioRecordingEngine.LateOutcome.FAILED_RAW_KEPT)
        staged.delete()
    }

    @Test
    fun `a recorder replaced during the late wait ends the wait at once`() {
        val old = binder()
        RecorderConnection.onBinderReceived(recorderSaying(old, finishLine(UNFINALISED, null, null)))
        val e = engine().also { it.rememberStartBinderForTest(old); it.latePollMsForTest = 1L; it.lateFileProbe = { true } }
        e.release()
        RecorderConnection.onBinderReceived(recorderSaying(binder(), finishLine(UNFINALISED, null, null, id = 1)))
        val t0 = System.nanoTime()
        e.completeLateFinish(waitMs = 30_000L)
        assertTrue((System.nanoTime() - t0) / 1_000_000L < 5_000L)
        assertEquals(FinishState.UNFINALISED, e.finishState)
    }

    @Test
    fun `a recorder file that came back with no levels is decoded after the call, lossy, off the release`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b, finishLine(FINALISED, true, true)))
        val e = engine().also { it.rememberStartBinderForTest(b) }
        val track = com.baba.callvault.services.recording.verdict.CaptureLevelTrack.Builder(2).also { t -> repeat(100) { t.add(intArrayOf(3000, 3000)) } }.build()
        var decoded = 0
        e.levelDecoderForTest = {
            decoded++
            ScrcpyLevelDecode.Outcome(com.baba.callvault.server.CaptureLevels(2, 10_000L, 3000, 3000, track = track, lossy = true), false, "whole file")
        }
        e.release()
        assertEquals("nothing decoded on the release", 0, decoded)
        assertTrue("the decode runs in the late step", e.isFinishingLate)
        e.completeLateFinish(waitMs = 1_000L)
        assertEquals(1, decoded)
        assertTrue(e.lateLevels!!.lossy)
        assertEquals(FinishState.FINALISED, e.finishState)
    }

    @Test
    fun `a recorder file that sent its levels is not decoded`() {
        val b = binder()
        val track = com.baba.callvault.services.recording.verdict.CaptureLevelTrack.Builder(2).also { t -> repeat(100) { t.add(intArrayOf(3000, 3000)) } }.build()
        val levels = com.baba.callvault.server.CaptureLevels.wireText(com.baba.callvault.server.CaptureLevels(2, 10_000L, 3000, 3000, track = track))
        RecorderConnection.onBinderReceived(recorderSaying(b, levels + "\n" + finishLine(FINALISED, true, true)))
        val e = engine().also { it.rememberStartBinderForTest(b) }
        e.levelDecoderForTest = { throw AssertionError("must not decode a measured file") }
        e.release()
        assertFalse(e.isFinishingLate)
    }

    @Test
    fun `a momentary null recorder during the late wait is not a replaced recorder`() {
        val b = binder()
        val r = recorderSaying(b, finishLine(UNFINALISED, null, null), finishLine(UNFINALISED, null, null), finishLine(FINALISED, true, true))
        RecorderConnection.onBinderReceived(r)
        val e = engine().also { it.rememberStartBinderForTest(b); it.latePollMsForTest = 1L; it.lateFileProbe = { true }; it.levelDecoderForTest = { ScrcpyLevelDecode.Outcome(null, false, "x") } }
        e.release()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        e.completeLateFinish(waitMs = 3_000L)
        assertEquals(FinishState.FINALISED, e.finishState)
    }

    @Test
    fun `a decode whose file open blocks ends at the watchdog as not measured, and the late step returns`() {
        val b = binder()
        RecorderConnection.onBinderReceived(recorderSaying(b, finishLine(FINALISED, true, true)))
        val e = engine().also { it.rememberStartBinderForTest(b); it.decodeWatchdogMsForTest = 300L }
        e.levelDecoderForTest = { Thread.sleep(60_000L); ScrcpyLevelDecode.Outcome(null, false, "never") }
        e.release()
        val t0 = System.nanoTime()
        e.completeLateFinish(waitMs = 1_000L)
        val ms = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("bounded: $ms ms", ms < 3_000L)
        assertEquals(null, e.lateLevels)
    }

    @Test
    fun `a release that never ran has no finish to report`() {
        assertEquals(FinishState.UNKNOWN, engine().finishState)
    }

    @Test
    fun `the capture path is named from the modes the session took`() {
        assertEquals(CapturePath.SCRCPY_DAEMON, AudioRecordingEngine().apply { setCaptureModesForTest(daemon = true, handoff = false) }.capturePath())
        assertEquals(CapturePath.HANDOFF, AudioRecordingEngine().apply { setCaptureModesForTest(daemon = false, handoff = true) }.capturePath())
        assertEquals(CapturePath.SCRCPY_LOCAL, AudioRecordingEngine().apply { setCaptureModesForTest(daemon = false, handoff = false) }.capturePath())
    }

    @Test
    fun `a slow ping is unknown, never a lost recorder, the release is bounded and a good file is not a failure`() {
        val started = mockk<IBinder>(relaxed = true) {
            every { pingBinder() } answers { Thread.sleep(6_000L); true }
            every { isBinderAlive } returns true
        }
        val e = engine().also { it.rememberStartBinderForTest(started) }
        RecorderConnection.onBinderReceived(recorder(started))
        val t0 = System.nanoTime()
        e.release()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("release took $ms ms", ms < 4_000)
        assertFalse("a ping that did not answer in time says nothing about the recorder", e.recorderLostAtRelease)
    }

    @Test
    fun `an explicit false ping, a dead binder, a null binder and a changed binder are lost`() {
        val dead = binder(alive = false)
        RecorderConnection.onBinderReceived(recorder(dead))
        assertTrue(engine().also { it.rememberStartBinderForTest(dead) }.apply { release() }.recorderLostAtRelease)

        val notAnswering = mockk<IBinder>(relaxed = true) {
            every { pingBinder() } returns false
            every { isBinderAlive } returns true
        }
        RecorderConnection.onBinderReceived(recorder(notAnswering))
        assertTrue(engine().also { it.rememberStartBinderForTest(notAnswering) }.apply { release() }.recorderLostAtRelease)
    }

    @Test
    fun `a ping that throws is unknown too`() {
        val throwing = mockk<IBinder>(relaxed = true) {
            every { pingBinder() } throws IllegalStateException("binder")
            every { isBinderAlive } returns true
        }
        RecorderConnection.onBinderReceived(recorder(throwing))
        assertFalse(engine().also { it.rememberStartBinderForTest(throwing) }.apply { release() }.recorderLostAtRelease)
    }
}
