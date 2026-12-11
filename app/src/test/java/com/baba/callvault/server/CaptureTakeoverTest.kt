package com.baba.callvault.server

import android.os.ParcelFileDescriptor
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 (BabApps #400), slice (a): the recorder's gate and lock logic, through the real [RecordSlot] and [TakeoverState]. */
class CaptureTakeoverTest {

    private class FakeRecord(val disposed: AtomicInteger = AtomicInteger()) : TakeoverRecord {
        override val audioSessionId = 77
        override val bufferSizeInFrames = 4800
        override fun read(buffer: ByteArray, offset: Int, size: Int) = -1
        override fun timestamp(): TakeoverTimestamp? = null
        override fun stop() {}
        override fun release() { disposed.incrementAndGet() }
    }

    /** The real slot, so "installed", "disposed by its own thread" and "taken" are the production semantics. */
    private class FakeFeed(private val onEnded: () -> Unit = {}) : TakeoverFeedPort {
        val slot = RecordSlot<TakeoverRecord> { r -> RecordRelease.run({ r.stop() }, { r.release() }) }
        var started = 0
        var startThrows: Throwable? = null
        override fun install(record: TakeoverRecord, allowed: () -> Boolean) = slot.install(record, allowed)
        override fun start(capture: OpenedCapture, pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor) { startThrows?.let { throw it }; started++ }
        override fun stop() {
            val r = slot.take() ?: return
            RecordRelease.run({ r.stop() }, { r.release() })
            onEnded()
        }
    }

    private class FakeDeps : TakeoverDeps {
        var recording = false
        var voip = false
        var proof: (Set<Int>, () -> Boolean) -> ProofResult = { _, _ -> ProofResult.Proven }
        var mode = ModeRead.IN_CALL
        var openHook: () -> Unit = {}
        var openThrows = false
        var openResult: () -> OpenResult = { OpenResult(OpenedCapture(FakeRecord(), 2, 48_000), null) }
        val calls = ArrayList<String>()
        var releaseHeldHook: () -> Unit = {}
        var lastOpened: TakeoverRecord? = null
        override fun isRecording() = recording
        override fun hasVoipSession() = voip
        override fun releaseHeld() { calls += "releaseHeld" }
        override fun releaseHeldForProof() { calls += "releaseHeldForProof"; releaseHeldHook() }
        override fun prove(sessions: Set<Int>, shouldStop: () -> Boolean): ProofResult { calls += "prove"; return proof(sessions, shouldStop) }
        override fun readMode(): ModeRead { calls += "mode"; return mode }
        override fun open(source: String, rate: Int, channels: Int): OpenResult {
            calls += "open"
            openHook()
            if (openThrows) error("boom")
            return openResult().also { lastOpened = it.capture?.record }
        }
    }

    private class Rig(lockWaitMs: Long = 100L, openBoundMs: Long = 10_000L, clock: () -> Long = { 0L }) {
        val state = TakeoverState(clock)
        val gate = Any()
        val deps = FakeDeps()
        val trace = TakeoverTrace()
        lateinit var takeover: CaptureTakeover
        val feed = FakeFeed { takeover.onFeedEnded() }
        init { takeover = CaptureTakeover(state, gate, deps, feed, trace, lockWaitMs, openBoundMs) }
        val pcm: ParcelFileDescriptor = mockk(relaxed = true)
        val ctl: ParcelFileDescriptor = mockk(relaxed = true)
        fun open() { synchronized(gate) { state.onDelivery() } }
        fun ask(token: Long = 1L) = takeover.takeOver(pcm, ctl, "voice_call", 48_000, 2, token)
    }

    @Test(timeout = 30_000)
    fun `a clean takeover answers TAKEN with the shape, keeps the pipes for the feed and stays busy until the feed ends`() {
        val r = Rig(); r.open()
        val reply = r.ask()
        assertEquals(TakeoverReply(TakeoverCode.TAKEN, 48_000, 2), reply)
        assertEquals(1, r.feed.started)
        assertEquals(listOf("releaseHeldForProof", "prove", "mode", "open"), r.deps.calls)
        verify(exactly = 0) { r.pcm.close() }
        verify(exactly = 0) { r.ctl.close() }
        assertTrue("busy until the slot is emptied", r.state.isBusy())
        r.takeover.stop()
        assertFalse(r.state.isBusy())
        assertEquals(1, (r.deps.lastOpened as FakeRecord).disposed.get())
    }

    @Test(timeout = 30_000)
    fun `a token of 0 is refused before anything runs and both pipes are closed`() {
        val r = Rig(); r.open()
        assertEquals(TakeoverCode.REFUSED_NO_TOKEN, r.ask(0L).code)
        assertTrue(r.deps.calls.isEmpty())
        verify(exactly = 1) { r.pcm.close() }
        verify(exactly = 1) { r.ctl.close() }
        assertFalse(r.state.isBusy())
    }

    @Test(timeout = 30_000)
    fun `no open handoff is refused`() {
        val r = Rig()
        assertEquals(TakeoverCode.REFUSED_NOT_OPEN, r.ask().code)
        assertTrue(r.deps.calls.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `a null pipe or no channels is refused as bad arguments`() {
        val r = Rig(); r.open()
        assertEquals(TakeoverCode.REFUSED_BAD_ARGS, r.takeover.takeOver(null, r.ctl, "voice_call", 48_000, 2, 1L).code)
        assertEquals(TakeoverCode.REFUSED_BAD_ARGS, r.takeover.takeOver(r.pcm, r.ctl, "voice_call", 48_000, 0, 1L).code)
        assertEquals(TakeoverCode.REFUSED_BAD_ARGS, r.takeover.takeOver(r.pcm, r.ctl, null, 48_000, 2, 1L).code)
        assertFalse(r.state.isBusy())
    }

    @Test(timeout = 30_000)
    fun `one takeover per call token, even after a refusal`() {
        val r = Rig(); r.open()
        r.deps.mode = ModeRead.NOT_A_CALL
        assertEquals(TakeoverCode.REFUSED_NO_CALL, r.ask(5L).code)
        r.deps.mode = ModeRead.IN_CALL
        assertEquals(TakeoverCode.REFUSED_ALREADY, r.ask(5L).code)
    }

    @Test(timeout = 30_000)
    fun `a running recording, an app call or another takeover refuses with OTHER_CAPTURE`() {
        val r = Rig(); r.open()
        r.deps.recording = true
        assertEquals(TakeoverCode.REFUSED_OTHER_CAPTURE, r.ask(1L).code)
        r.deps.recording = false; r.deps.voip = true
        assertEquals(TakeoverCode.REFUSED_OTHER_CAPTURE, r.ask(2L).code)
        r.deps.voip = false; r.state.takeoverBusy.set(true)
        assertEquals(TakeoverCode.REFUSED_OTHER_CAPTURE, r.ask(3L).code)
        assertTrue("a refusal never clears someone else's busy flag... the refused call did not set it", r.state.isBusy())
    }

    @Test(timeout = 30_000)
    fun `the takeover lock is waited for with a bound and BUSY does nothing (N1)`() {
        val r = Rig(lockWaitMs = 60L); r.open()
        val held = CountDownLatch(1); val release = CountDownLatch(1)
        val holder = Thread { r.takeover.lock.lock(); held.countDown(); release.await(5, TimeUnit.SECONDS); r.takeover.lock.unlock() }
        holder.start(); held.await()
        val t0 = System.nanoTime()
        val reply = r.ask()
        val waitedMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(TakeoverCode.REFUSED_BUSY, reply.code)
        assertTrue("it waited for the bound, not for ever: $waitedMs ms", waitedMs < 3_000)
        assertTrue("nothing was released, proven or opened", r.deps.calls.isEmpty())
        assertFalse("its busy flag is cleared by its own finally", r.state.isBusy())
        verify(exactly = 1) { r.pcm.close() }
        release.countDown(); holder.join()
    }

    @Test(timeout = 30_000)
    fun `stop never uses the collecting release, only the takeover's own step does`() {
        val r = Rig(); r.open()
        r.takeover.stop()
        assertEquals(listOf("releaseHeld"), r.deps.calls)
    }

    @Test(timeout = 30_000)
    fun `a stop before the old input is released refuses as stopped and opens nothing`() {
        val r = Rig(); r.open()
        var fired = false
        r.deps.releaseHeldHook = { if (!fired) { fired = true; r.takeover.stop() } }
        assertEquals(TakeoverCode.REFUSED_STOPPED, r.ask().code)
        assertFalse(r.deps.calls.contains("prove"))
        assertFalse(r.deps.calls.contains("open"))
        assertFalse(r.state.isBusy())
    }

    @Test(timeout = 30_000)
    fun `a stop during the proof ends the proof and refuses as stopped`() {
        val r = Rig(); r.open()
        r.deps.proof = { _, shouldStop -> r.takeover.stop(); assertTrue(shouldStop()); ProofResult.Unproven(ProofCode.STILL_LISTED) }
        assertEquals(TakeoverCode.REFUSED_STOPPED, r.ask().code)
        assertFalse(r.deps.calls.contains("open"))
    }

    @Test(timeout = 30_000)
    fun `an unproven release opens nothing and says which way`() {
        val r = Rig(); r.open()
        r.deps.proof = { _, _ -> ProofResult.Unproven(ProofCode.UNPARSEABLE) }
        val reply = r.ask()
        assertEquals(TakeoverReply(TakeoverCode.RELEASE_UNPROVEN, why = ProofCode.UNPARSEABLE), reply)
        assertFalse(r.deps.calls.contains("mode"))
        assertFalse(r.deps.calls.contains("open"))
        assertFalse(r.state.isBusy())
    }

    @Test(timeout = 30_000)
    fun `an unreadable or non-call audio mode opens nothing (unknown is never a call)`() {
        for ((mode, code) in listOf(ModeRead.NOT_A_CALL to TakeoverCode.REFUSED_NO_CALL, ModeRead.UNKNOWN to TakeoverCode.REFUSED_MODE_UNKNOWN)) {
            val r = Rig(); r.open(); r.deps.mode = mode
            assertEquals(code, r.ask().code)
            assertFalse(r.deps.calls.contains("open"))
        }
        val c = Rig(); c.open(); c.deps.mode = ModeRead.IN_COMMUNICATION
        assertEquals(TakeoverCode.TAKEN, c.ask().code)
    }

    @Test(timeout = 30_000)
    fun `an open that fails answers which way and clears busy`() {
        val r = Rig(); r.open()
        r.deps.openResult = { OpenResult(null, OpenFailure.START_FAILED) }
        assertEquals(TakeoverCode.START_FAILED, r.ask().code)
        assertFalse(r.state.isBusy())
        val o = Rig(); o.open()
        o.deps.openResult = { OpenResult(null, OpenFailure.OPEN_FAILED) }
        assertEquals(TakeoverCode.OPEN_FAILED, o.ask().code)
    }

    @Test(timeout = 30_000)
    fun `an open that throws answers ERROR, closes both pipes and clears busy`() {
        val r = Rig(); r.open(); r.deps.openThrows = true
        assertEquals(TakeoverCode.ERROR, r.ask().code)
        verify(exactly = 1) { r.pcm.close() }
        verify(exactly = 1) { r.ctl.close() }
        assertFalse(r.state.isBusy())
    }

    @Test(timeout = 30_000)
    fun `a stop that lands during the open disposes the late record on its own thread and installs nothing`() {
        val r = Rig(); r.open()
        val rec = FakeRecord()
        r.deps.openResult = { OpenResult(OpenedCapture(rec, 2, 48_000), null) }
        r.deps.openHook = { r.takeover.stop() }
        assertEquals(TakeoverCode.REFUSED_STOPPED, r.ask().code)
        assertEquals("disposed exactly once", 1, rec.disposed.get())
        assertNull(r.feed.slot.current)
        assertEquals(0, r.feed.started)
        assertFalse(r.state.isBusy())
        verify(exactly = 1) { r.pcm.close() }
    }

    @Test(timeout = 30_000)
    fun `call A's open finishing after A's stop and B's first delivery is refused LATE_OPEN and B's slot is untouched (R5-M1)`() {
        val r = Rig(); r.open()
        val rec = FakeRecord()
        r.deps.openResult = { OpenResult(OpenedCapture(rec, 2, 48_000), null) }
        r.deps.openHook = { r.takeover.stop(); r.open() } // A ends, B begins
        assertEquals(TakeoverCode.REFUSED_LATE_OPEN, r.ask().code)
        assertEquals(1, rec.disposed.get())
        assertNull("B's slot holds nothing of A's", r.feed.slot.current)
        assertTrue("B's handoff is still open", r.state.handoffOpen.get())
        assertTrue(r.trace.dump().contains("LATE_OPEN_DISPOSED"))
    }

    @Test(timeout = 30_000)
    fun `busy stays set after a stop until the takeover's own dispose (L4)`() {
        val r = Rig(); r.open()
        val inOpen = CountDownLatch(1); val go = CountDownLatch(1)
        r.deps.openHook = { inOpen.countDown(); go.await(5, TimeUnit.SECONDS) }
        var reply: TakeoverReply? = null
        val t = Thread { reply = r.ask() }
        t.start(); inOpen.await()
        r.takeover.stop()
        assertTrue("a stop does not clear it", r.state.isBusy())
        go.countDown(); t.join(5_000)
        assertEquals(TakeoverCode.REFUSED_STOPPED, reply?.code)
        assertFalse(r.state.isBusy())
    }

    @Test(timeout = 30_000)
    fun `stop never waits for the takeover lock (M1)`() {
        val r = Rig(); r.open()
        val held = CountDownLatch(1); val done = AtomicBoolean(false)
        val holder = Thread { r.takeover.lock.lock(); held.countDown(); while (!done.get()) Thread.sleep(5); r.takeover.lock.unlock() }
        holder.start(); held.await()
        val stopper = Thread { r.takeover.stop() }
        stopper.start(); stopper.join(2_000)
        assertFalse("stop returned while the lock was held for ever", stopper.isAlive)
        assertFalse(r.state.handoffOpen.get())
        done.set(true); holder.join()
    }

    @Test(timeout = 30_000)
    fun `the proof reads a snapshot, so a stop that empties the ids cannot change a pass in flight (L2)`() {
        val r = Rig(); r.open(); r.state.noteSession(11); r.state.noteSession(12)
        var seen: Set<Int> = emptySet()
        r.deps.proof = { ids, _ -> r.takeover.stop(); seen = ids; ProofResult.Proven }
        r.ask()
        assertEquals(setOf(11, 12), seen)
        assertTrue(r.state.sessionsSnapshot().isEmpty())
    }

    @Test(timeout = 30_000)
    fun `the start latch refuses while a takeover is busy and claims otherwise (M5)`() {
        val s = TakeoverState(); val gate = Any(); val rec = AtomicBoolean(false)
        s.takeoverBusy.set(true)
        assertFalse(RecordingLatch.claim(gate, rec, s)); assertFalse(rec.get())
        s.takeoverBusy.set(false)
        assertTrue(RecordingLatch.claim(gate, rec, s)); assertTrue(rec.get())
        assertFalse("a second claim loses", RecordingLatch.claim(gate, rec, s))
    }

    @Test(timeout = 30_000)
    fun `a takeover that sets busy in its CAS blocks a start that comes next, and a recording blocks the takeover`() {
        val r = Rig(); r.open()
        val rec = AtomicBoolean(false)
        r.deps.openHook = { assertFalse("a start during the takeover is refused", RecordingLatch.claim(r.gate, rec, r.state)) }
        assertEquals(TakeoverCode.TAKEN, r.ask().code)
        assertFalse(rec.get())
    }

    // ---- round 2 ----

    @Test(timeout = 20_000)
    fun `M1 - an open that never returns is bounded, answers a refusal, clears busy and disposes the late record when it comes`() {
        val r = Rig(openBoundMs = 300L); r.open()
        val hang = CountDownLatch(1)
        val late = FakeRecord()
        // A native open is not interruptible: the bounded call interrupts its thread at the give-up, and the open still comes back later.
        r.deps.openResult = {
            var released = false
            while (!released) released = try { hang.await(30, TimeUnit.SECONDS) } catch (e: InterruptedException) { false }
            OpenResult(OpenedCapture(late, 2, 48_000), null)
        }
        val reply = r.ask() // on today's code this never returns: the JUnit timeout is the RED
        assertTrue("an unanswered open is never TAKEN: $reply", reply.code != TakeoverCode.TAKEN)
        assertEquals("the answer names the timeout", "OPEN_TIMEOUT", reply.code.name)
        assertFalse("busy is cleared, so the next call is not locked out", r.state.isBusy())
        assertEquals("nothing was started", 0, r.feed.started)
        verify(exactly = 1) { r.pcm.close() }
        hang.countDown() // the open comes back late
        assertTrue("the late record is disposed by its own thread, never installed", (0 until 200).any { if (late.disposed.get() == 1) true else { Thread.sleep(25); false } })
        assertNull(r.feed.slot.current)
    }

    @Test(timeout = 20_000)
    fun `Kotlin M3 - a late ask of an earlier call is refused STALE and touches nothing, the current call's token is served`() {
        var now = 1_000L
        val r = Rig(clock = { now })
        r.open() // call A's first delivery at 1000
        r.takeover.stop() // A ends
        now = 5_000L
        r.open() // call B's first delivery at 5000
        r.deps.calls.clear() // A's stop released the held record; only what the asks do from here is looked at
        val tokenA = (900L shl TakeoverTokenTime.COUNTER_BITS) or 1L
        val tokenB = (4_000L shl TakeoverTokenTime.COUNTER_BITS) or 2L
        assertEquals(TakeoverCode.REFUSED_STALE_CALL, r.ask(tokenA).code)
        assertTrue("nothing ran for the stale ask", r.deps.calls.isEmpty())
        assertFalse(r.state.isBusy())
        assertEquals("a stale ask does not spend B's one try", TakeoverCode.TAKEN, r.ask(tokenB).code)
    }

    @Test(timeout = 20_000)
    fun `a BUSY answer did nothing, so the call's one try is not spent`() {
        val r = Rig(lockWaitMs = 50)
        r.open()
        r.takeover.lock.lock()
        try {
            val answers = java.util.concurrent.atomic.AtomicReference<TakeoverCode>()
            val t = Thread { answers.set(r.ask(9L).code) }; t.start(); t.join(5_000)
            assertEquals(TakeoverCode.REFUSED_BUSY, answers.get())
        } finally { r.takeover.lock.unlock() }
        assertEquals("the same token may ask again", TakeoverCode.TAKEN, r.ask(9L).code)
    }

    @Test(timeout = 20_000)
    fun `an Error from the feed's thread start (not an Exception) releases the record, clears busy, closes the pipes and answers ERROR`() {
        val r = Rig(); r.open()
        r.feed.startThrows = OutOfMemoryError("no thread")
        val reply = r.ask()
        assertEquals(TakeoverCode.ERROR, reply.code)
        assertFalse("busy cleared", r.state.isBusy())
        assertEquals("the installed record was released", 1, (r.deps.lastOpened as FakeRecord).disposed.get())
        verify(exactly = 1) { r.pcm.close() }
        verify(exactly = 1) { r.ctl.close() }
    }

    @Test(timeout = 30_000)
    fun `M4 - the first delivery of a call clears the recorder's trace, a re-arm does not`() {
        val r = Rig()
        r.trace.note(TakeoverTrace.Event.PRECOND, TakeoverCode.REFUSED_BUSY)
        assertTrue(r.takeover.onFirstDelivery())
        assertEquals("the last call's lines are gone", "", r.trace.dump())
        r.trace.note(TakeoverTrace.Event.RESTORED)
        assertFalse(r.takeover.onFirstDelivery())
        assertTrue("a re-arm keeps this call's lines", r.trace.dump().contains("RESTORED"))
    }
}
