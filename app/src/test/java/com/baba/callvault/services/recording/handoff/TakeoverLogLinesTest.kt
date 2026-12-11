package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.TakeoverCtl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D2 round 2, M3: the gate result, the gap clock, a stream gap, a restore, a zero side and the tail reach the ALWAYS-ON log as typed lines,
 * through the real ports (not a debug-only AppLogger). A field report can tell a proven pass from an unproven one and a measured gap from a guess.
 */
class TakeoverLogLinesTest {
    private fun ports(lines: MutableList<String>): HandoffTakeoverPorts {
        val hooks = TakeoverHooks(
            resilientAvailable = { true }, recorder = { RecorderRead.OK }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
            ask = { _, _, _, _, _, _ -> null }, stopRecorder = {}, source = "voice_call", token = 1L, countState = { CountState.COUNT },
            shapeReference = { ShapeReference.NONE }, resumed = { _, _ -> }, recorderTrace = { null }, line = { lines += it.render() },
        )
        return HandoffTakeoverPorts(hooks, -1, 1, 48_000, { null }, ShapeReference.NONE, { 0L }, {}, {})
    }

    @Test
    fun `the gate's result names the outcome, the shape it measured, the identical share and the counted time`() {
        val lines = ArrayList<String>(); val p = ports(lines)
        p.gateVerdict(GateVerdict.Pass(shapeProven = true), CaptureShape.SEPARATED, 3, 2_000)
        p.gateVerdict(GateVerdict.Pass(shapeProven = false), CaptureShape.UNKNOWN, 40, 2_100)
        p.gateVerdict(GateVerdict.Fail(GateFail.SIDES_ZERO, 1), CaptureShape.UNKNOWN, 100, 2_000)
        assertEquals("takeover both-sides check: PASS fail=NONE channel=0 shape=SEPARATED identical=3% counted=2000ms", lines[0])
        assertTrue(lines[1], lines[1].startsWith("takeover both-sides check: PASS_SHAPE_UNPROVEN fail=NONE"))
        assertEquals("takeover both-sides check: FAIL fail=SIDES_ZERO channel=1 shape=UNKNOWN identical=100% counted=2000ms", lines[2])
    }

    @Test
    fun `the first gap says its length and which clock it came from`() {
        val lines = ArrayList<String>(); val p = ports(lines)
        p.firstFrame(FirstGap.of(1_500_000_000L, true, 1_000_000_000L, 2_000_000_000L))
        p.firstFrame(FirstGap.of(500_000_000L, true, 1_000_000_000L, 2_000_000_000L))
        p.firstFrame(FirstGap.of(1_000L, false, 1_000_000_000L, 3_000_000_000L))
        assertEquals(listOf(
            "takeover first frame: gap=500ms clock=MEASURED",
            "takeover first frame: gap=0ms clock=NEGATIVE",
            "takeover first frame: gap=2000ms clock=UNTRUSTED",
        ), lines)
    }

    @Test
    fun `a stream gap, a restore, a zero side and the tail are always-on lines`() {
        val lines = ArrayList<String>(); val p = ports(lines)
        p.streamGap(TakeoverCtl.GapKind.OVERRUN, 125)
        p.streamGap(TakeoverCtl.GapKind.DROP, 40)
        p.streamRestored()
        p.addTail(2_000)
        assertEquals(listOf(
            "takeover stream gap: OVERRUN 125ms",
            "takeover stream gap: DROP 40ms",
            "takeover stream: the capture was restored or re-routed; the both-sides check is re-armed",
            "takeover tail of up to 2000ms could not be saved at the stop",
        ), lines)
    }

    @Test
    fun `a line that cannot be written never throws into the relay thread`() {
        val hooks = TakeoverHooks(
            resilientAvailable = { true }, recorder = { RecorderRead.OK }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
            ask = { _, _, _, _, _, _ -> null }, stopRecorder = {}, source = "voice_call", token = 1L, countState = { CountState.COUNT },
            shapeReference = { ShapeReference.NONE }, resumed = { _, _ -> }, recorderTrace = { null }, line = { error("log is down") },
        )
        val p = HandoffTakeoverPorts(hooks, -1, 1, 48_000, { null }, ShapeReference.NONE, { 0L }, {}, {})
        p.streamRestored(); p.addTail(1)
    }

    @Test
    fun `r3 H3 - a gap whose both-sides check never passed is unchecked, one that passed is not, and none at all is neither`() {
        val none = ports(ArrayList())
        assertEquals("no capture was taken over", false, none.gapUnchecked())
        val ended = ports(ArrayList())
        ended.firstFrame(FirstGap.of(1_500_000_000L, true, 1_000_000_000L, 2_000_000_000L))
        assertEquals("the call ended before the check passed", true, ended.gapUnchecked())
        val passed = ports(ArrayList())
        passed.firstFrame(FirstGap.of(1_500_000_000L, true, 1_000_000_000L, 2_000_000_000L)); passed.resumed(500L, true)
        assertEquals("the check passed", false, passed.gapUnchecked())
    }

    @Test
    fun `r3 H3 - the end of a takeover that left an unchecked gap marks the call's encoder, once, and a clean one marks nothing`() {
        val marked = java.util.concurrent.atomic.AtomicInteger()
        val hooks = TakeoverHooks(
            resilientAvailable = { true }, recorder = { RecorderRead.OK }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
            ask = { _, _, _, _, _, _ -> null }, stopRecorder = {}, source = "voice_call", token = 1L, countState = { CountState.COUNT },
            shapeReference = { ShapeReference.NONE }, resumed = { _, _ -> }, recorderTrace = { null }, line = {},
        )
        val enc = io.mockk.mockk<HandoffEncoder>(relaxed = true) { io.mockk.every { noteTakeoverUnchecked() } answers { marked.incrementAndGet(); Unit } }
        val p = HandoffTakeoverPorts(hooks, -1, 1, 48_000, { enc }, ShapeReference.NONE, { 0L }, {}, {})
        p.noteEnd(); assertEquals("no gap: nothing marked", 0, marked.get())
        p.firstFrame(FirstGap.of(1_500_000_000L, true, 1_000_000_000L, 2_000_000_000L))
        p.noteEnd(); assertEquals(1, marked.get())
    }
}
