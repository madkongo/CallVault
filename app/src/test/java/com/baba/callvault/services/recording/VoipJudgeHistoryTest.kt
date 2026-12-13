/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.VoipJudgeHistory.DumpPermit
import com.baba.callvault.services.recording.VoipJudgeHistory.State
import com.baba.callvault.services.recording.VoipJudgeSignal.Sig
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipNormalModePolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #579 rounds 3 and 4: the process-wide judge history, as pure transitions (memo, bucket, floors, retention, retry, lines). */
class VoipJudgeHistoryTest {

    private val h = VoipJudgeHistory
    private fun sig(vararg piids: Int, recs: Int = 1) =
        VoipJudgeSignal.sigOf(piids.map { "AudioPlaybackConfiguration piid:$it type:unknown u/pid:-1/-1 state:started" }, List(recs) { 100 + it to 7 })

    @Test
    fun `the sequence moves only when the signature value changes, so duplicate callbacks and a repeated empty list are no news`() {
        var s = State()
        val playing = sig(87)
        s = h.observe(s, playing)
        assertEquals(1, s.sigSeq)
        repeat(4) { s = h.observe(s, playing) }
        assertEquals(1, s.sigSeq)
        s = h.observe(s, Sig.EMPTY)
        assertEquals(2, s.sigSeq)
        s = h.observe(s, Sig.EMPTY)
        assertEquals(2, s.sigSeq)
        s = h.observe(s, playing)
        assertEquals(3, s.sigSeq)
    }

    // ---- I5: the memo keeps audio-only answers, for ten minutes each ----

    @Test
    fun `the memo remembers 256 answers, the oldest goes first, and a key that is used again stays`() {
        var s = State()
        for (n in 0 until 300) s = h.memoPut(s, "k$n", Verdict.NO_VOICE_PLAYER, 1_000L)
        assertEquals(256, s.memo.size)
        assertFalse(h.memoHas(s, "k0", 1_000L))
        assertTrue(h.memoHas(s, "k44", 1_000L))
        assertTrue(h.memoHas(s, "k299", 1_000L))
        s = h.memoPut(s, "k44", Verdict.NO_VOICE_RECORDING, 1_000L)
        for (n in 300 until 330) s = h.memoPut(s, "k$n", Verdict.NO_VOICE_PLAYER, 1_000L)
        assertTrue("a key written again is not the oldest", h.memoHas(s, "k44", 1_000L))
        assertFalse(h.memoHas(s, "k45", 1_000L))
        assertEquals(256, s.memo.size)
    }

    @Test
    fun `I5 only the audio-only verdicts are remembered, a Telecom or a timing answer never is`() {
        var s = State()
        for (v in Verdict.values()) s = h.memoPut(s, v.name, v, 1_000L)
        assertEquals(setOf("NO_VOICE_PLAYER", "NO_VOICE_RECORDING", "NOT_ON_ALLOW_LIST"), s.memo.keys)
        assertNull("NO_TELECOM_CALL is asked again: Telecom follows the audio by a moment", h.memoAnswer(s, "NO_TELECOM_CALL", 1_000L))
    }

    @Test
    fun `I5 a memo entry answers for ten minutes, then reads as absent`() {
        val s = h.memoPut(State(), "k", Verdict.NOT_ON_ALLOW_LIST, 1_000L)
        assertEquals("NOT_ON_ALLOW_LIST", h.memoAnswer(s, "k", 1_000L + VoipJudgeHistory.MEMO_TTL_MS - 1))
        assertNull(h.memoAnswer(s, "k", 1_000L + VoipJudgeHistory.MEMO_TTL_MS))
    }

    @Test
    fun `I5 the memo is forgotten at the retention reset and at every host back`() {
        var s = h.memoPut(h.observe(State(), sig(3)), sig(3).value, Verdict.NO_VOICE_PLAYER, 1_000L)
        assertTrue(h.hostBackIdle(s).memo.isEmpty())
        assertTrue(h.planHostBack(s, 2_000L, null, false).state.memo.isEmpty())
        s = h.candidateEnded(s, 2_000L)
        assertEquals("a short gap keeps it", 1, h.candidateFormed(s, 3_000L).memo.size)
        assertTrue(h.candidateFormed(s, 2_000L + VoipJudgeHistory.RETAIN_MS).memo.isEmpty())
    }

    @Test
    fun `a signature the memo answers is never pulled again, however many callbacks repeat it`() {
        var s = h.observe(State(), sig(87))
        assertNotNull(h.planSignal(s, 1_000L))
        s = h.memoPut(s, s.sig.value, Verdict.NO_VOICE_PLAYER, 1_000L)
        repeat(100) { assertNull(h.planSignal(s, 2_000L + it)) }
    }

    @Test
    fun `a signature without both a call-voice player and recording is never pulled`() {
        assertNull(h.planSignal(h.observe(State(), sig(87, recs = 0)), 1_000L))
        assertNull(h.planSignal(State(), 1_000L))
    }

    // ---- I2: the bucket never goes into debt ----

    @Test
    fun `a new signature takes a token and runs now while the burst lasts, then at the next token, and says it was deferred`() {
        var s = State()
        val at = 5_000_000L
        for (n in 1..32) {
            s = h.observe(s, sig(n))
            val plan = h.planSignal(s, at)!!
            assertEquals("pull $n", at, plan.atMs)
            assertFalse(plan.budgetDeferred)
            s = plan.state
        }
        s = h.observe(s, sig(33))
        val deferred = h.planSignal(s, at)!!
        assertEquals(at + 30_000L, deferred.atMs)
        assertTrue(deferred.budgetDeferred)
    }

    @Test
    fun `I2 after thirty minutes of new signature churn a pull waits at most one token`() {
        var s = State()
        var now = 10_000_000L
        var worst = 0L
        for (n in 1..(30 * 60 / 5)) {             // a new signature every 5 s for 30 minutes, every one reserving a token
            s = h.observe(s, sig(n))
            val plan = h.planSignal(s, now)!!
            worst = maxOf(worst, plan.atMs - now)
            s = plan.state
            now += 5_000L
        }
        assertTrue("worst wait $worst ms", worst <= VoipJudgeSignal.BUCKET_REFILL_MS)
    }

    @Test
    fun `I2 a refunded reservation is a token back, and a first judge takes a token only when one is there`() {
        var b = VoipJudgeSignal.Bucket(creditMs = 0L, atMs = 0L)
        b = VoipJudgeSignal.take(b, 0L)
        assertEquals("an empty bucket stays empty: no debt", 0L, b.creditMs)
        b = VoipJudgeSignal.refund(b, 0L)
        assertEquals(VoipJudgeSignal.BUCKET_REFILL_MS, b.creditMs)
        assertEquals("the refunded token is there now", 0L, VoipJudgeSignal.reserve(b, 0L).readyAtMs)
    }

    // ---- I4: tried signatures and the one retry ----

    @Test
    fun `I4b a failed read of a signature gets one retry, a second failure of the same signature none, a new signature its own`() {
        var s = State()
        val (afterFirst, first) = h.takeRetry(s, "p=5;r=100/7", 1_000L)
        assertTrue(first)
        s = afterFirst
        assertFalse("the same audio failed again: the slow timer asks", h.takeRetry(s, "p=5;r=100/7", 2_000L).second)
        assertTrue("other audio is its own", h.takeRetry(s, "p=6;r=100/7", 2_000L).second)
    }

    @Test
    fun `a signature the last lookup began to read is not pulled again by its repeats, a changed one is`() {
        var s = h.observe(State(), sig(5))
        s = h.judgeStarted(s, s.sig.value)
        s = h.judgeEnded(s, LookupKind.BINDER_THREW, 1_000L, 10_000L)
        assertNull(h.planSignal(s, 2_000L))
        s = h.observe(s, sig(6))
        assertNotNull(h.planSignal(s, 2_000L))
    }

    // ---- D6, I3: the dump floor and the free dump ----

    @Test
    fun `D6 every dump that ran sets the floor to now plus at least ten seconds, a fast one too, and a binder that threw sets none`() {
        val fast = h.judgeEnded(State(), LookupKind.DUMP_NO_ANSWER, 100_000L, null)
        assertEquals(110_000L, fast.dumpFloorAtMs)
        val answered = h.judgeEnded(State(), LookupKind.DUMP, 100_000L, null)
        assertEquals(110_000L, answered.dumpFloorAtMs)
        assertEquals(0L, h.judgeEnded(State(), LookupKind.BINDER_THREW, 100_000L, null).dumpFloorAtMs)
        assertEquals(0L, h.judgeEnded(State(), LookupKind.NONE, 100_000L, null).dumpFloorAtMs)
        val (slow, _, _) = h.afterSlowJudge(State(pacer = VoipNormalModePolicy.SlowPacer(mapOf(LookupKind.DUMP to 40_000L), mapOf(LookupKind.DUMP to "k"))), LookupKind.DUMP, "k", 200_000L, 0)
        assertEquals("a slow dump: its own grown gap", 280_000L, slow.dumpFloorAtMs)
    }

    @Test
    fun `I3 a first judge whose dump would wait over ten seconds dumps at once, twelve times an hour, then waits for the floor`() {
        var s = State(dumpFloorAtMs = 1_300_000L)
        var now = 1_000_000L
        repeat(VoipJudgeHistory.FREE_DUMPS_PER_HOUR) {
            assertEquals(DumpPermit.FREE, h.dumpPermit(s, now, firstJudgeFree = true))
            s = h.freeDumpSpent(s, now)
            now += 1_000L
        }
        assertEquals(DumpPermit.DEFER(1_300_000L, capFull = true), h.dumpPermit(s, now, firstJudgeFree = true))
        assertEquals("a later judge waits for the floor", DumpPermit.DEFER(1_300_000L, capFull = false), h.dumpPermit(s, now, firstJudgeFree = false))
        assertEquals("an hour later the free dumps are back", DumpPermit.FREE, h.dumpPermit(s.copy(dumpFloorAtMs = now + 3_700_000L), now + 3_600_000L, true))
    }

    @Test
    fun `I3 a floor ten seconds away or less is waited for, a passed floor is no wait`() {
        val s = State(dumpFloorAtMs = 1_010_000L)
        assertEquals(DumpPermit.DEFER(1_010_000L, false), h.dumpPermit(s, 1_000_000L, firstJudgeFree = true))
        assertEquals(DumpPermit.NOW, h.dumpPermit(s, 1_010_000L, firstJudgeFree = false))
    }

    @Test
    fun `I3 the free dumps of the hour are forgotten at the retention reset`() {
        var s = State()
        repeat(12) { s = h.freeDumpSpent(s, 1_000L + it) }
        s = h.candidateEnded(s, 2_000L)
        assertEquals(0, h.freeDumpsInHour(h.candidateFormed(s, 2_000L + VoipJudgeHistory.RETAIN_MS), 2_000L + VoipJudgeHistory.RETAIN_MS))
    }

    @Test
    fun `on the dump path a pull waits for the dump floor and a live judge lifts it`() {
        var s = h.judgeEnded(State(), LookupKind.DUMP_NO_ANSWER, 100_000L, 20_000L)
        val held = h.planSignal(h.observe(s, sig(1)), 101_000L)!!
        assertEquals(110_000L, held.atMs)
        assertTrue(held.floorDeferred)
        s = h.judgeEnded(s, LookupKind.LIVE, 110_000L, 10_000L)
        assertFalse(s.lastWasDump)
        assertEquals(111_000L, h.planSignal(h.observe(s, sig(2)), 111_000L)!!.atMs)
    }

    @Test
    fun `the fast tries and the gaps survive a pair that re-forms, and are fresh only after ten minutes with no candidate`() {
        var s = State(tries = 5)
        s = h.judgeEnded(s, LookupKind.DUMP, 1_000L, 10_000L)
        s = s.copy(pacer = VoipNormalModePolicy.afterSlowJudge(s.pacer, LookupKind.DUMP, "x").pacer)
        s = h.candidateEnded(s, 20_000L)
        val soon = h.candidateFormed(s, 25_000L)
        assertEquals(5, soon.tries)
        assertEquals(s.pacer, soon.pacer)
        assertEquals(s.dumpFloorAtMs, soon.dumpFloorAtMs)
        val late = h.candidateFormed(s, 20_000L + VoipJudgeHistory.RETAIN_MS)
        assertEquals(0, late.tries)
        assertEquals(VoipNormalModePolicy.SlowPacer(), late.pacer)
        assertEquals(0L, late.dumpFloorAtMs)
        assertEquals(s.bucket, late.bucket)
    }

    // ---- I7, I9: host back ----

    @Test
    fun `I7 a host back keeps the dump floor and the dump gaps, and forgets the presence gaps`() {
        var s = h.judgeEnded(State(), LookupKind.DUMP_NO_ANSWER, 1_000L, 10_000L)
        s = s.copy(pacer = VoipNormalModePolicy.afterSlowJudge(s.pacer, LookupKind.DUMP_NO_ANSWER, null).pacer)
        s = s.copy(pacer = VoipNormalModePolicy.afterSlowJudge(s.pacer, LookupKind.BINDER_THREW, null).pacer)
        for (back in listOf(h.hostBackIdle(s), h.planHostBack(h.observe(s, sig(4)), 2_000L, "b", false).state)) {
            assertEquals(s.dumpFloorAtMs, back.dumpFloorAtMs)
            assertEquals(20_000L, VoipNormalModePolicy.afterSlowJudge(back.pacer, LookupKind.DUMP_NO_ANSWER, null).delayMs)
            assertEquals(10_000L, VoipNormalModePolicy.afterSlowJudge(back.pacer, LookupKind.BINDER_THREW, null).delayMs)
        }
    }

    @Test
    fun `I9 a host back of the binder whose dump still hangs forgets nothing, another binder forgets as usual`() {
        var s = State(pacer = VoipNormalModePolicy.afterSlowJudge(VoipNormalModePolicy.SlowPacer(), LookupKind.BINDER_THREW, null).pacer)
        s = h.dumpHung(s, "b1")
        val same = h.hostBackIdle(s, "b1", slotStillHung = true)
        assertEquals(s.pacer, same.pacer)
        assertEquals("b1", same.hungBinder)
        val other = h.hostBackIdle(s, "b2", slotStillHung = false)
        assertEquals(10_000L, VoipNormalModePolicy.afterSlowJudge(other.pacer, LookupKind.BINDER_THREW, null).delayMs)
        assertNull(other.hungBinder)
    }

    @Test
    fun `a host back with a pair pending reserves a token, at most one token away, and one with nothing pending waits on a doubling floor`() {
        var s = h.observe(State(bucket = VoipJudgeSignal.Bucket(0L, 1_000_000L)), sig(9))
        val plan = h.planHostBack(s, 1_000_000L, null, false)
        assertTrue(plan.pendingUnread)
        assertEquals(1_030_000L, plan.atMs)
        s = State()
        val ats = ArrayList<Long>()
        var now = 1_000_000L
        repeat(3) { val p = h.planHostBack(s, now, null, false); ats += p.atMs - now; s = p.state; now += 1_000L }
        assertEquals(0L, ats[0])
        assertTrue(ats[1] in 8_000L..10_000L)
        assertTrue(ats[2] in 25_000L..30_000L)
    }

    // ---- I8, I6: lines ----

    @Test
    fun `I8 at most 200 judge lines a day, the rest are counted and the count goes with the next line written`() {
        var s = State()
        var written = 0
        for (n in 1..250) {
            val (next, ok, _) = h.admitDaily(s, 1_000L + n)
            s = next
            if (ok) written++
        }
        assertEquals(200, written)
        assertEquals(50, s.unsaid)
        val (_, ok, unsaid) = h.admitDaily(s, 2_000L + 86_400_000L)
        assertTrue("a new day writes again", ok)
        assertEquals(50, unsaid)
    }

    @Test
    fun `I6 an unknown state word is said once per process, at most sixteen words`() {
        var s = State()
        val (s1, first) = h.newUnknownWords(s, setOf("ducked"))
        assertEquals(listOf("ducked"), first)
        s = s1
        assertTrue(h.newUnknownWords(s, setOf("ducked")).second.isEmpty())
        val (s2, many) = h.newUnknownWords(s, (1..40).map { "w$it" }.toSet())
        assertEquals(15, many.size)
        assertTrue(h.newUnknownWords(s2, setOf("another")).second.isEmpty())
    }

    // ---- C2: a kind's gap grows on every dump that runs ----

    @Test
    fun `C2 dumps outside the slow phase grow their kind's gap on the slow curve, so the floor goes 10, 20, 40 s and stops at 300 s`() {
        var s = State()
        var now = 100_000L
        val floors = ArrayList<Long>()
        repeat(8) {
            s = h.judgeEnded(s, LookupKind.DUMP_NO_ANSWER, now, null)
            floors += s.dumpFloorAtMs - now
            now = s.dumpFloorAtMs
        }
        assertEquals(listOf(10_000L, 20_000L, 40_000L, 80_000L, 160_000L, 300_000L, 300_000L, 300_000L), floors)
    }

    @Test
    fun `C2 a slow judge's dump grows its gap once, by its pacer, not again on its end`() {
        val (s, delay, _) = h.afterSlowJudge(State(pacer = VoipNormalModePolicy.SlowPacer(mapOf(LookupKind.DUMP_NO_ANSWER to 20_000L))), LookupKind.DUMP_NO_ANSWER, null, 0L, 0)
        assertEquals(40_000L, delay)
        assertEquals(40_000L, s.pacer.gaps[LookupKind.DUMP_NO_ANSWER])
        assertEquals(40_000L, s.dumpFloorAtMs)
    }

    @Test
    fun `C2 a live read or a binder that threw grows no dump gap`() {
        for (kind in listOf(LookupKind.LIVE, LookupKind.BINDER_THREW, LookupKind.NONE)) {
            assertTrue(kind.name, h.judgeEnded(State(), kind, 1_000L, null).pacer.gaps.isEmpty())
        }
    }
}
