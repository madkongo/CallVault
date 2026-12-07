package com.baba.callvault.services.recording.handoff

import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.mockk.mockk
import java.io.FileDescriptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #400 / #529, owner decision 2026-12-07: the recorder takeover ships OFF in 2.5.2 (OnePlus 12: refused, or "resumed after 765 ms" with ~11 s missing).
 * With the gate at its shipped default, a handoff capture that ends for good never opens a takeover capture and ends exactly as 2.5.1 did: the
 * engine is told of the early end (a failed call), nothing says "resumed". The takeover code itself is tested with the gate forced on elsewhere.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TakeoverSwitchedOffTest {
    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)
    private var alive: Thread? = null

    @After fun reset() {
        alive?.interrupt(); HandoffReceiver.setEncodeThreadForTest(null)
        HandoffReceiver.resetTakeoverForTest(); HandoffReceiver.abort(); HandoffReceiver.setHeldForTest(null, 0, false)
    }

    private class Said { val lines = ArrayList<String>(); val told = ArrayList<String>(); var asks = 0; var stops = 0; var resumed = 0 }

    private fun begin(said: Said) {
        val hooks = TakeoverHooks(
            resilientAvailable = { true }, recorder = { RecorderRead.OK }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
            ask = { _, _, _, _, _, _ -> said.asks++; null }, stopRecorder = { said.stops++ }, source = "voice_call", token = 7L, countState = { CountState.COUNT },
            shapeReference = { ShapeReference.NONE }, resumed = { _, _ -> said.resumed++ }, recorderTrace = { null }, line = { said.lines += it.render() },
        )
        HandoffReceiver.callEndWaitMsForTest = 10L
        HandoffReceiver.begin(target, onCaptureEnded = { said.told += it.render() }, callUp = { true }, takeover = hooks)
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = true, keepSession = true)
        alive = Thread { try { Thread.sleep(60_000) } catch (_: InterruptedException) {} }.apply { isDaemon = true; start() }
        HandoffReceiver.setEncodeThreadForTest(alive)
        HandoffReceiver.setSinkReadEndForTest(ParcelFileDescriptor.createPipe()[0])
    }

    private fun end(cause: EndCause) = HandoffReceiver.endCaptureAndReleaseForTest(
        AudioHandoffNative.DrainExit.INVALIDATED, HandoffEarlyEnd.Outcome.REBUILD_FAILED, 1, HandoffReceiver.currentSession, cause,
    )

    @Test
    fun `the shipped default is OFF`() {
        assertFalse(TakeoverSwitch.isOn())
    }

    @Test
    fun `an end for good with the takeover off opens no takeover capture and ends as 2_5_1 did`() {
        val said = Said(); begin(said)
        end(EndCause.REBUILD_REFUSED)
        assertEquals("the recorder is never asked for a takeover capture", 0, said.asks)
        assertEquals("no recorder stop for a takeover that never ran", 0, said.stops)
        assertEquals("nothing says resumed", 0, said.resumed)
        assertTrue(said.lines.toString(), said.lines.none { it.contains("resum", ignoreCase = true) || it.contains("takeover started") })
        assertEquals("the engine is told of the early end, so the call is a failure", 1, said.told.size)
        assertTrue(said.told.single(), said.told.single().contains("invalidated"))
        assertFalse("the leftover capture was released", HandoffReceiver.holdsCapture())
    }

    @Test
    fun `the build says once, always-on, that the takeover is switched off`() {
        val said = Said(); begin(said)
        end(EndCause.REBUILD_REFUSED)
        assertEquals(said.lines.toString(), 1, said.lines.count { it.contains("takeover not tried: SWITCHED_OFF") })
    }

    @Test fun `a segment end is refused for a live session with hooks while off, and accepted once the gate is on`() {
        begin(Said())
        HandoffReceiver.setStopFlagForTest(java.nio.ByteBuffer.allocateDirect(16).order(java.nio.ByteOrder.nativeOrder()))
        try {
            val session = HandoffReceiver.currentSession
            assertFalse("off: refused", HandoffReceiver.requestSegmentEnd(session, "COMPOSITE;near=0;uids=1000;ims=0"))
            TakeoverSwitch.forceForTest(true)
            assertTrue("on: the same live session accepts it, so the gate is what refused", HandoffReceiver.requestSegmentEnd(session, "COMPOSITE;near=0;uids=1000;ims=0"))
        } finally { HandoffReceiver.setStopFlagForTest(null) }
    }
}
