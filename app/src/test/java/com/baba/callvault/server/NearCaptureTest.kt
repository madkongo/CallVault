package com.baba.callvault.server

import com.baba.callvault.utils.safelog.templates.VoipLines as V
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The near feeder's decision and swap, driven with fake records and fake system readers: the order is mute sample, then
 * the blocked verdict, then the quiet streak, then open / swap / release (the session-level seam for review C120).
 */
class NearCaptureTest {

    private class Rec(private val live: AtomicInteger) {
        val stopped = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        init { live.incrementAndGet() }
        fun release() { if (released.compareAndSet(false, true)) live.decrementAndGet() }
    }

    private val live = AtomicInteger(0)
    private val stopRequested = AtomicBoolean(false)
    private var muteState: Boolean? = false
    private var mode: Int? = 3
    private var muteReads = 0
    /** Null: the platform will not say. The pause tests set false, the real-silencing tests true. */
    private var silenced: Boolean? = null
    private val lines = ArrayList<String>()
    private var swaps = 0
    private var callAppLive: Boolean? = null
    private var callAppLiveReads = 0
    /** What the re-take gate reads for other apps' captures (G03 §5.3); the old tests are the nobody-else-captures case. */
    private var others: OtherCaptures.Reading = OtherCaptures.Reading.None

    private val slot = RecordSlot<Rec> { it.release() }
    private val quiet = QuietMicStreak(15)
    /** #412 G3: the system's flag as read on the n-th read (1-based, polls and the rescue's own fresh read alike); null: always [muteState]. */
    private var flagRead: ((Int) -> Boolean?)? = null
    private val muteWatch = MicMuteWatch({ muteReads++; val f = flagRead; if (f != null) f(muteReads) else muteState }, pollMs = 20)
    private val modeWatch = CallModeWatch({ mode }, pollMs = 20)
    private val near = NearCapture(slot, quiet, muteWatch, modeWatch, { !stopRequested.get() }, { it.release() }, { lines += it.render() }, { lines += it.render() }, otherCaptures = { if (others === OtherCaptures.Reading.None) freshReadNext = true; others })

    /** Set by the gate's read of a nobody-else answer: the very next flag read is the rescue's own fresh one (it follows the gate's read). */
    private var freshReadNext = false
    private val freshReadClears: (Int) -> Boolean? = { if (freshReadNext) { freshReadNext = false; false } else true }

    private var opened = 0
    private var onOpen: () -> Unit = {}
    private fun open(@Suppress("UNUSED_PARAMETER") old: Rec): Rec? { opened++; onOpen(); return Rec(live) }

    private fun chunk(rec: Rec, atMs: Long, allZero: Boolean = true, paused: Boolean = false) =
        near.onChunk(rec, allZero, paused, atMs, { silenced }, ::open, { swaps++ }, { callAppLiveReads++; callAppLive })

    private fun feedZero(rec: Rec, from: Long, count: Int): List<NearCapture.Result<Rec>> =
        (0 until count).map { chunk(rec, from + it * 20L) }

    private fun start(): Rec {
        val r = Rec(live); slot.install(r) { true }; modeWatch.sample(0); return r
    }

    @Test
    fun `zero chunks while muted never open a record`() {
        val rec = start(); muteState = true
        val results = feedZero(rec, 100, 300)
        assertEquals(0, opened)
        assertTrue(results.all { it.kind == NearCapture.Kind.IDLE })
        assertTrue(muteWatch.muted)
    }

    @Test
    fun `an unmuted quiet mic re-takes after 15 chunks, swaps once and releases the old record after the swap`() {
        val rec = start()
        val results = feedZero(rec, 100, 15)
        assertEquals(1, results.count { it.kind == NearCapture.Kind.RETOOK })
        assertEquals(1, swaps)
        assertTrue(rec.released.get())
        assertSame(results.last().fresh, slot.current)
        assertEquals(1, live.get())
    }

    @Test
    fun `an unreadable mute state keeps the old behaviour`() {
        val rec = start(); muteState = null
        assertEquals(1, feedZero(rec, 100, 15).count { it.kind == NearCapture.Kind.RETOOK })
        assertFalse(muteWatch.readable)
    }

    @Test
    fun `a nonzero chunk on an unmuted call never asks the system about mute`() {
        val rec = start()
        repeat(200) { chunk(rec, 100L + it * 20, allZero = false) }
        assertEquals(0, muteReads)
    }

    @Test
    fun `a mute with Android reporting the record silenced is re-taken anyway`() {
        val rec = start(); muteState = true; silenced = true
        assertEquals(1, feedZero(rec, 100, 15).count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test
    fun `unmuting restarts the streak from zero`() {
        val rec = start(); muteState = true
        feedZero(rec, 100, 14)
        muteState = false
        val after = feedZero(rec, 1_000, 14)
        assertTrue(after.all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(NearCapture.Kind.RETOOK, chunk(rec, 1_400).kind)
    }

    @Test
    fun `quiet right after the call audio ended is left alone`() {
        val rec = start(); mode = 0
        assertTrue(feedZero(rec, 100, 60).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
        assertTrue(near.endNote.contains("no re-take"))
    }

    @Test
    fun `a call that left call mode but goes on is re-taken after the window (LINE hand-back)`() {
        val rec = start(); mode = 0
        feedZero(rec, 100, 50)
        assertEquals(0, opened)
        val late = feedZero(rec, 10_000, 20)
        assertEquals(1, late.count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test
    fun `stop requested means no re-take`() {
        val rec = start(); stopRequested.set(true)
        assertTrue(feedZero(rec, 100, 60).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
    }

    @Test
    fun `stop during the re-take leaves no live record and releases nothing early`() {
        val rec = start()
        var takenWasReleased = false
        onOpen = {
            stopRequested.set(true)
            val taken = slot.take()
            takenWasReleased = taken?.released?.get() == true
            taken?.release()
        }
        val results = feedZero(rec, 100, 15)
        assertEquals(1, results.count { it.kind == NearCapture.Kind.REJECTED })
        assertFalse("stop must have been handed a record that was not already released", takenWasReleased)
        assertEquals(0, swaps)
        assertEquals(0, live.get())
        assertNull(slot.current)
    }

    @Test
    fun `an open that fails keeps the silenced record`() {
        val rec = start()
        val failing = NearCapture(slot, quiet, muteWatch, modeWatch, { true }, { it.release() }, { }, { }, otherCaptures = { others })
        val results = (0 until 15).map { failing.onChunk(rec, true, false, 100L + it * 20, { null }, { null }, { swaps++ }) }
        assertEquals(1, results.count { it.kind == NearCapture.Kind.OPEN_FAILED })
        assertFalse(rec.released.get())
        assertEquals(1, live.get())
    }

    @Test
    fun `a fresh record that fails to start is released and the old one kept`() {
        val rec = start()
        val failing = NearCapture(slot, quiet, muteWatch, modeWatch, { true }, { it.release() }, { lines += it.render() }, { lines += it.render() }, { IllegalStateException("start refused") }, otherCaptures = { others })
        var fresh: Rec? = null
        val results = (0 until 15).map {
            failing.onChunk(rec, true, false, 100L + it * 20, { null }, { Rec(live).also { r -> fresh = r } }, { swaps++ })
        }
        assertEquals(1, results.count { it.kind == NearCapture.Kind.OPEN_FAILED })
        assertTrue(fresh!!.released.get())
        assertFalse(rec.released.get())
        assertSame(rec, slot.current)
        assertEquals(0, swaps)
        assertEquals(1, live.get())
        assertTrue(lines.any { it.contains("failed to start") && it.contains("IllegalStateException") && !it.contains("start refused") })
    }

    @Test
    fun `after a failed start the streak tries again later`() {
        val rec = start()
        var fail = true
        val flaky = NearCapture(slot, quiet, muteWatch, modeWatch, { true }, { it.release() }, { }, { }, { if (fail) IllegalStateException("x") else null }, otherCaptures = { others })
        val first = (0 until 15).map { flaky.onChunk(rec, true, false, 100L + it * 20, { null }, { Rec(live) }, { swaps++ }) }
        assertEquals(1, first.count { it.kind == NearCapture.Kind.OPEN_FAILED })
        fail = false
        val second = (0 until 15).map { flaky.onChunk(rec, true, false, 1_000L + it * 20, { null }, { Rec(live) }, { swaps++ }) }
        assertEquals(1, second.count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test
    fun `the mute lines say milliseconds since capture start, not uptime, and keep every digit`() {
        val rec = start()
        muteWatch.sample(0)
        muteState = true
        chunk(rec, 1_234_567L)
        muteState = false
        chunk(rec, 1_234_600L, allZero = false)
        val said = lines.filter { it.contains("mic mute turned on") || it.contains("mic unmuted") }
        assertEquals(lines.toString(), 2, said.size)
        assertTrue(said.toString(), said[0].contains("at 1234567ms since capture start"))
        assertTrue(said.toString(), said[1].contains("since capture start"))
        assertTrue(lines.toString(), lines.none { it.contains("uptime") })
    }

    // Audit #3 (stale mute): a mute that was already on when the capture began and never changed is not the user's;
    // when the call app's own capture is live (not silenced) we are the one that is dead, so the mic is re-taken.

    private fun startMutedAtBegin(): Rec {
        muteState = true
        val r = start()
        muteWatch.sample(0)
        return r
    }

    @Test
    fun `a stale mute whose flag reads not muted at the moment of the re-take is re-taken and the verdict is logged`() {
        val rec = startMutedAtBegin(); callAppLive = true
        // 15 polls (reads 2..16) say muted; the rescue's own fresh read (the 17th) says the flag is cleared.
        flagRead = { n -> n != 17 }
        assertEquals(1, feedZero(rec, 100, 15).count { it.kind == NearCapture.Kind.RETOOK })
        assertTrue(muteWatch.diagnostics(0).contains("stale"))
    }

    @Test
    fun `a real global mute is never re-taken even though the call app capture is live and not silenced (G3)`() {
        val rec = startMutedAtBegin(); callAppLive = true // the flag keeps reading muted, as under a real mute
        val results = feedZero(rec, 100, 60)
        assertEquals(0, results.count { it.kind == NearCapture.Kind.RETOOK })
        assertEquals(0, opened)
        val diag = muteWatch.diagnostics(0)
        assertTrue(diag, diag.contains("could not tell whose mute"))
        assertFalse(diag, diag.contains("the mute is not the user's"))
    }

    @Test
    fun `a flag that cannot be read at the moment of the re-take is not a licence to re-take (G3)`() {
        val rec = startMutedAtBegin(); callAppLive = true
        flagRead = { n -> if (n == 17) null else true }
        assertEquals(0, feedZero(rec, 100, 15).count { it.kind == NearCapture.Kind.RETOOK })
        assertTrue(muteWatch.diagnostics(0).contains("could not tell whose mute"))
    }

    @Test
    fun `a stale mute with the call app not capturing is the user's and is left alone`() {
        val rec = startMutedAtBegin(); callAppLive = false
        assertEquals(0, feedZero(rec, 100, 60).count { it.kind == NearCapture.Kind.RETOOK })
        assertTrue(muteWatch.diagnostics(0).contains("no re-take"))
    }

    @Test
    fun `an unknown call app state never re-takes under a mute`() {
        val rec = startMutedAtBegin(); callAppLive = null
        assertEquals(0, feedZero(rec, 100, 60).count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test
    fun `a mute pressed during the call is the user's, never re-taken, and the case that could be stale is logged`() {
        val rec = start(); muteState = false
        muteWatch.sample(0)                    // the capture's own start sample, as in the session
        chunk(rec, 100, allZero = false)
        muteState = true; callAppLive = true
        assertEquals(0, feedZero(rec, 2_000, 300).count { it.kind == NearCapture.Kind.RETOOK })
        val diag = muteWatch.diagnostics(0)
        assertTrue(diag, diag.contains("mute began during the call"))
        assertTrue(diag, diag.contains("call app capturing"))
    }

    @Test
    fun `the mid-call case is logged once however long the mute lasts`() {
        val rec = start(); muteState = false
        muteWatch.sample(0)
        chunk(rec, 100, allZero = false)
        muteState = true; callAppLive = true
        feedZero(rec, 2_000, 600)
        assertEquals(1, muteWatch.diagnostics(0).lines().count { it.contains("mute began during the call") })
    }

    @Test
    fun `stale-mute rescues are bounded per call to one`() {
        val rec = startMutedAtBegin(); callAppLive = true
        // Every 16th read is the rescue's own fresh read (it follows 15 polls); it always says cleared. The polls say muted.
        flagRead = { n -> !(n > 1 && (n - 1) % 16 == 0) }
        val results = feedZero(rec, 100, 15 * 10)
        assertEquals(1, NearCapture.MAX_STALE_RESCUES)
        assertEquals(NearCapture.MAX_STALE_RESCUES, results.count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test
    fun `a stale mute refused by the gate writes no re-taking verdict and spends no rescue (a Live other capture)`() {
        val rec = startMutedAtBegin(); callAppLive = true; flagRead = freshReadClears
        others = OtherCaptures.Reading.Live(10304, VoipCallCandidates.SOURCE_VOICE_COMMUNICATION)
        assertEquals(0, feedZero(rec, 100, 60).count { it.kind == NearCapture.Kind.RETOOK })
        assertEquals(0, opened)
        val diag = muteWatch.diagnostics(0)
        assertFalse(diag, diag.contains("re-taking"))
        assertFalse(diag, diag.contains("already made"))
        assertTrue(diag, diag.contains(V.RT_MUTE_STALE_NO_RETAKE.text))
    }

    @Test
    fun `a refused rescue leaves the budget whole, so the first allowed streak still re-takes`() {
        val rec = startMutedAtBegin(); callAppLive = true; flagRead = freshReadClears
        others = OtherCaptures.Reading.Live(10304, VoipCallCandidates.SOURCE_MIC)
        assertEquals(0, feedZero(rec, 100, 45).count { it.kind == NearCapture.Kind.RETOOK })
        others = OtherCaptures.Reading.None
        assertEquals(1, feedZero(rec, 2_000, 45).count { it.kind == NearCapture.Kind.RETOOK })
        val diag = muteWatch.diagnostics(0)
        assertTrue(diag, diag.contains("re-taking"))
    }

    @Test
    fun `a stale mute whose own record Android says is not silenced claims no re-take the gate would then refuse`() {
        val rec = startMutedAtBegin(); callAppLive = true; silenced = false
        flagRead = { n -> n != 17 } // the rescue's own fresh read (after 15 polls) would say cleared
        assertEquals(0, feedZero(rec, 100, 60).count { it.kind == NearCapture.Kind.RETOOK })
        val diag = muteWatch.diagnostics(0)
        assertFalse(diag, diag.contains("re-taking"))
    }

    @Test
    fun `Android saying the record is silenced still rescues a real mute spell as before`() {
        val rec = start(); muteState = false
        muteWatch.sample(0)
        chunk(rec, 100, allZero = false)
        muteState = true; silenced = true
        assertEquals(1, feedZero(rec, 2_000, 15).count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test
    fun `a definite answer is asked once per mute spell`() {
        val rec = start(); muteState = false
        muteWatch.sample(0)
        chunk(rec, 100, allZero = false)
        muteState = true; callAppLive = true
        feedZero(rec, 2_000, 600)
        assertEquals(1, callAppLiveReads)
        muteState = false
        feedZero(rec, 20_000, 20)
        muteState = true
        feedZero(rec, 30_000, 600)
        assertEquals("a new spell asks again", 2, callAppLiveReads)
    }

    @Test
    fun `an unknown answer keeps asking until it is known`() {
        val rec = start(); muteState = false
        muteWatch.sample(0)
        chunk(rec, 100, allZero = false)
        muteState = true; callAppLive = null
        feedZero(rec, 2_000, 150)
        assertEquals(true, callAppLiveReads > 1)
    }

    // The pause-versus-silenced decision through the real onChunk sequence (OP9 WhatsApp: 33 re-takes in 40 s of pauses).

    @Test
    fun `zeros that Android says are not silenced are a pause - no re-take and counted`() {
        val rec = start(); silenced = false
        assertTrue(feedZero(rec, 100, 150).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
        assertEquals(0, swaps)
        assertEquals(1, quiet.quietRunsAvoided)
        assertTrue(quiet.diagnostics().contains("no re-take"))
    }

    @Test
    fun `zeros that Android says are silenced are re-taken`() {
        val rec = start(); silenced = true
        val results = feedZero(rec, 100, 15)
        assertEquals(1, results.count { it.kind == NearCapture.Kind.RETOOK })
        assertEquals(true, results.last { it.kind == NearCapture.Kind.RETOOK }.platformSilenced)
        assertEquals(0, quiet.quietRunsAvoided)
    }

    @Test
    fun `zeros when Android will not say are re-taken as before`() {
        val rec = start(); silenced = null
        assertEquals(1, feedZero(rec, 100, 15).count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test
    fun `zeros when the silenced read throws are re-taken as before`() {
        val rec = start()
        val throwing = (0 until 15).map {
            near.onChunk(rec, true, false, 100L + it * 20, { error("no api") }, ::open, { swaps++ })
        }
        assertEquals(1, throwing.count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test
    fun `a mute is still avoided and the quiet-run count stays zero`() {
        val rec = start(); muteState = true; silenced = false
        assertTrue(feedZero(rec, 100, 300).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
        assertEquals(0, quiet.quietRunsAvoided)
        assertTrue(quiet.avoided > 0)
    }

    @Test
    fun `a quiet run that becomes silenced part-way is re-taken at the next check`() {
        val rec = start(); silenced = false
        assertTrue(feedZero(rec, 100, 150).all { it.kind == NearCapture.Kind.IDLE })
        silenced = true
        assertEquals(1, feedZero(rec, 10_000, 15).count { it.kind == NearCapture.Kind.RETOOK })
    }
}
