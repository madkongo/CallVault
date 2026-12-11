package com.baba.callvault.services.recording.handoff

import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.baba.callvault.utils.safelog.SafeLine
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
 * G02-D2 slice (d): the real receiver chooses between today's end and the takeover. A takeover that is not eligible, refused or failed ends
 * exactly as today (the early-end notice reaches the engine), and the cause of an end decides whether a takeover is tried at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffReceiverTakeoverWiringTest {
    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)
    private var alive: Thread? = null

    @After fun reset() {
        alive?.interrupt(); HandoffReceiver.setEncodeThreadForTest(null)
        HandoffReceiver.resetTakeoverForTest(); HandoffReceiver.abort(); HandoffReceiver.setHeldForTest(null, 0, false)
    }

    private class Said { val lines = ArrayList<String>(); val told = ArrayList<String>(); var stops = 0 }

    private fun hooks(said: Said, recorder: RecorderRead = RecorderRead.OLD, call: CallRead = CallRead.UP) = TakeoverHooks(
        resilientAvailable = { true }, recorder = { recorder }, callRead = { call }, shizukuHost = { false }, appCallRecording = { false },
        ask = { _, _, _, _, _, _ -> null }, stopRecorder = { said.stops++ }, source = "voice_call", token = 7L, countState = { CountState.COUNT },
        shapeReference = { ShapeReference.NONE }, resumed = { _, _ -> }, recorderTrace = { null }, line = { said.lines += it.render() },
    )

    private fun begin(said: Said, h: TakeoverHooks?) {
        TakeoverSwitch.forceForTest(true) // the takeover is OFF in 2.5.2; its code keeps being tested for 2.5.3
        HandoffReceiver.callEndWaitMsForTest = 10L
        HandoffReceiver.begin(target, onCaptureEnded = { said.told += it.render() }, callUp = { true }, takeover = h)
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = true, keepSession = true)
        alive = Thread { try { Thread.sleep(60_000) } catch (_: InterruptedException) {} }.apply { isDaemon = true; start() }
        HandoffReceiver.setEncodeThreadForTest(alive)
    }

    private fun end(cause: EndCause) = HandoffReceiver.endCaptureAndReleaseForTest(
        AudioHandoffNative.DrainExit.INVALIDATED, HandoffEarlyEnd.Outcome.REBUILD_FAILED, 1, HandoffReceiver.currentSession, cause,
    )

    @Test
    fun `a source end with an old recorder releases the leftover first, says why no takeover, and ends loudly as today`() {
        val said = Said(); begin(said, hooks(said, recorder = RecorderRead.OLD))
        val pipe = ParcelFileDescriptor.createPipe(); HandoffReceiver.setSinkReadEndForTest(pipe[0])
        end(EndCause.REBUILD_REFUSED)
        assertTrue(said.lines.toString(), said.lines.any { it.contains("takeover not tried: RECORDER_OLD") })
        assertEquals("the engine is told, as today", 1, said.told.size)
        assertTrue("the early-end line carries the leftover's first stop result", said.told.single().contains("invalidated"))
        assertFalse("the leftover was taken and released", HandoffReceiver.holdsCapture())
        assertEquals("no recorder stop for a takeover that never asked", 0, said.stops)
    }

    @Test
    fun `an unreadable recording pipe refuses the takeover as SINK_UNKNOWN, never as drained`() {
        val said = Said(); begin(said, hooks(said, recorder = RecorderRead.OK))
        end(EndCause.BUDGET)
        assertTrue(said.lines.toString(), said.lines.any { it.contains("takeover not tried: SINK_UNKNOWN") })
        assertEquals(1, said.told.size)
    }

    @Test
    fun `a call that is not positively up refuses the takeover and still ends as today`() {
        val said = Said(); begin(said, hooks(said, recorder = RecorderRead.OK, call = CallRead.UNKNOWN))
        end(EndCause.REBUILD_LATE)
        assertTrue(said.lines.toString(), said.lines.any { it.contains("takeover not tried: CALL_UNKNOWN") })
        assertEquals(1, said.told.size)
    }

    @Test
    fun `a sink end is never taken over - no takeover line, today's early end`() {
        for (cause in listOf(EndCause.PIPE_BROKEN, EndCause.STAGE_FULL, EndCause.ENCODER_DEAD, EndCause.RELAY_NOT_DONE)) {
            val said = Said(); begin(said, hooks(said, recorder = RecorderRead.OK))
            end(cause)
            assertTrue("$cause: ${said.lines}", said.lines.none { it.contains("takeover") })
            assertEquals(cause.name, 1, said.told.size)
            HandoffReceiver.resetTakeoverForTest()
        }
    }

    @Test
    fun `without hooks the end is today's, with no takeover line`() {
        val said = Said(); begin(said, null)
        end(EndCause.REBUILD_REFUSED)
        assertTrue(said.lines.isEmpty())
        assertEquals(1, said.told.size)
    }

    @Test
    fun `the cap is one takeover attempt per call`() {
        val said = Said(); begin(said, hooks(said, recorder = RecorderRead.OK))
        end(EndCause.REBUILD_REFUSED)
        val first = said.lines.count { it.contains("takeover not tried") }
        assertEquals(1, first)
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 2_000, live = true, keepSession = true)
        end(EndCause.REBUILD_REFUSED)
        assertEquals("a second end of the same call goes today's way", first, said.lines.count { it.contains("takeover not tried") })
    }

    @Test
    fun `a stop that is already requested ends normally and tells nobody`() {
        val said = Said(); begin(said, hooks(said, recorder = RecorderRead.OK))
        HandoffReceiver.stop(50, 50)
        said.told.clear(); said.lines.clear()
        // A drain that was already inside its end when the stop came (the session is stopping): no early end is told.
        end(EndCause.REBUILD_REFUSED)
        assertTrue(said.told.toString(), said.told.isEmpty())
    }
}
