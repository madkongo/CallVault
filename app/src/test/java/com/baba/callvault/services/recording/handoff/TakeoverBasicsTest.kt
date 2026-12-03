package com.baba.callvault.services.recording.handoff

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 slice (d): the class of an end, the call token, the signal and the eligibility order. */
class TakeoverBasicsTest {

    @Test(timeout = 30_000)
    fun `source ends are taken over, sink ends keep today's loud end (D-1)`() {
        for (c in listOf(EndCause.REBUILD_REFUSED, EndCause.REBUILD_LATE, EndCause.REBUILD_THREW, EndCause.BUDGET, EndCause.CONVERT_OPEN, EndCause.SEGMENT_END)) assertEquals(c.name, EndClass.SOURCE, TakeoverClass.of(c))
        for (c in listOf(EndCause.RELAY_NOT_DONE, EndCause.PIPE_BROKEN, EndCause.STAGE_FULL, EndCause.ENCODER_DEAD)) assertEquals(c.name, EndClass.SINK, TakeoverClass.of(c))
        assertEquals(EndCause.values().size, 10) // G02-D3 added SEGMENT_END (a source end: K1's own segment end)
    }

    @Test(timeout = 30_000)
    fun `the cause of a decided end is read from the exit and the encoder, like HandoffEarlyEnd decides it`() {
        assertEquals(EndCause.ENCODER_DEAD, TakeoverClass.causeOfDecision(AudioHandoffNative.DrainExit.INVALIDATED, encoderAlive = false))
        assertEquals(EndCause.PIPE_BROKEN, TakeoverClass.causeOfDecision(AudioHandoffNative.DrainExit.PIPE_BROKEN, true))
        assertEquals(EndCause.STAGE_FULL, TakeoverClass.causeOfDecision(AudioHandoffNative.DrainExit.STAGE_FULL, true))
        assertEquals(EndCause.BUDGET, TakeoverClass.causeOfDecision(AudioHandoffNative.DrainExit.INVALIDATED, true))
    }

    @Test(timeout = 30_000)
    fun `a call token is never 0, and two app processes in one boot never make the same one (R5-M2)`() {
        assertNotEquals(0L, TakeoverToken.make(0L, 0L))
        assertNotEquals(0L, TakeoverToken.make(0L, 1L shl 20)) // the counter masked to 0 is skipped (r6 N2)
        assertNotEquals(TakeoverToken.make(1_000L, 7L), TakeoverToken.make(2_000L, 7L)) // the same counter value, a restarted app
        assertNotEquals(TakeoverToken.make(1_000L, 7L), TakeoverToken.make(1_000L, 8L))
    }

    @Test(timeout = 30_000)
    fun `the counter is masked to 20 bits and cannot spill into the start time bits (r6 N2)`() {
        val a = TakeoverToken.make(5L, 0x100001L)
        assertEquals((5L shl 20) or 1L, a)
        val b = TakeoverToken.make(5L, 0xFFFFFL)
        assertEquals((5L shl 20) or 0xFFFFFL, b)
        assertEquals(5L, b ushr 20)
    }

    @Test(timeout = 30_000)
    fun `the next token of this process is never 0 and always grows apart`() {
        val seen = (1..50).map { TakeoverToken.next(123_456L) }
        assertEquals(50, seen.toSet().size)
        assertFalse(seen.contains(0L))
    }

    @Test(timeout = 30_000)
    fun `a stop signalled before the wait began is not lost (L5)`() {
        val s = TakeoverSignal()
        s.set(TakeoverSignal.STOP)
        assertEquals(TakeoverSignal.STOP, s.await(TakeoverSignal.STOP or TakeoverSignal.FIRST, 5_000L))
    }

    @Test(timeout = 30_000)
    fun `a flag outside the mask does not wake the waiter, and a timeout answers 0`() {
        val s = TakeoverSignal()
        s.set(TakeoverSignal.GATE_PASS)
        assertEquals(0, s.await(TakeoverSignal.STOP, 30L))
    }

    @Test(timeout = 30_000)
    fun `a flag set from another thread wakes the waiter without any polling`() {
        val s = TakeoverSignal()
        val got = CountDownLatch(1)
        var word = 0
        val t = Thread { word = s.await(TakeoverSignal.FIRST, 10_000L); got.countDown() }
        t.start()
        s.set(TakeoverSignal.FIRST)
        assertTrue(got.await(5, TimeUnit.SECONDS))
        assertEquals(TakeoverSignal.FIRST, word)
    }

    private fun inputs(
        endClass: EndClass = EndClass.SOURCE, resilient: Boolean = true, current: Boolean = true, stopping: Boolean = false, call: CallRead = CallRead.UP,
        sink: SinkRead = SinkRead.DRAINED, shizuku: Boolean = false, recorder: RecorderRead = RecorderRead.OK, tried: Boolean = false, app: Boolean = false,
    ) = TakeoverEligibility.Inputs(endClass, resilient, current, stopping, call, sink, shizuku, recorder, tried, app)

    @Test(timeout = 30_000)
    fun `a clean source end is eligible`() = assertNull(TakeoverEligibility.decide(inputs()))

    @Test(timeout = 30_000)
    fun `each row refuses with its own code, in the design's order`() {
        assertEquals(SkipCode.SINK_LOST, TakeoverEligibility.decide(inputs(endClass = EndClass.SINK)))
        assertEquals(SkipCode.RESILIENT_UNAVAILABLE, TakeoverEligibility.decide(inputs(resilient = false)))
        assertEquals(SkipCode.NOT_CURRENT, TakeoverEligibility.decide(inputs(current = false)))
        assertEquals(SkipCode.STOPPING, TakeoverEligibility.decide(inputs(stopping = true)))
        assertEquals(SkipCode.CALL_NOT_UP, TakeoverEligibility.decide(inputs(call = CallRead.NOT_UP)))
        assertEquals(SkipCode.CALL_UNKNOWN, TakeoverEligibility.decide(inputs(call = CallRead.UNKNOWN)))
        assertEquals(SkipCode.SINK_BUSY, TakeoverEligibility.decide(inputs(sink = SinkRead.BUSY)))
        assertEquals(SkipCode.SINK_UNKNOWN, TakeoverEligibility.decide(inputs(sink = SinkRead.UNKNOWN)))
        assertEquals(SkipCode.SHIZUKU_HOST, TakeoverEligibility.decide(inputs(shizuku = true)))
        assertEquals(SkipCode.RECORDER_DOWN, TakeoverEligibility.decide(inputs(recorder = RecorderRead.DOWN)))
        assertEquals(SkipCode.RECORDER_OLD, TakeoverEligibility.decide(inputs(recorder = RecorderRead.OLD)))
        assertEquals(SkipCode.CAP_SPENT, TakeoverEligibility.decide(inputs(tried = true)))
        assertEquals(SkipCode.OTHER_CAPTURE, TakeoverEligibility.decide(inputs(app = true)))
        // the first refusal wins
        assertEquals(SkipCode.SINK_LOST, TakeoverEligibility.decide(inputs(endClass = EndClass.SINK, current = false, stopping = true, call = CallRead.NOT_UP)))
        assertEquals(SkipCode.STOPPING, TakeoverEligibility.decide(inputs(stopping = true, call = CallRead.UNKNOWN, tried = true)))
    }

    @Test(timeout = 30_000)
    fun `only a positive read is a call, and a conflict or no read never is (D-4)`() {
        assertEquals(CallRead.UP, CallRead.of(true, null))
        assertEquals(CallRead.UP, CallRead.of(null, true))
        assertEquals(CallRead.UP, CallRead.of(true, true))
        assertEquals(CallRead.NOT_UP, CallRead.of(false, false))
        assertEquals(CallRead.NOT_UP, CallRead.of(false, null))
        assertEquals(CallRead.UNKNOWN, CallRead.of(null, null))
        assertEquals(CallRead.UNKNOWN, CallRead.of(true, false)) // the other signal says the opposite
        assertEquals(CallRead.UNKNOWN, CallRead.of(false, true))
    }

    @Test(timeout = 30_000)
    fun `the recorder reads a token's creation time with the same bit split the app makes it with (r2 Kotlin M3)`() {
        val t = TakeoverToken.make(123_456L, 7L)
        assertEquals(123_456L, com.baba.callvault.server.TakeoverTokenTime.createdAtMs(t))
        assertEquals(1_000L, com.baba.callvault.server.TakeoverTokenTime.createdAtMs(TakeoverToken.next(1_000L)))
    }
}
