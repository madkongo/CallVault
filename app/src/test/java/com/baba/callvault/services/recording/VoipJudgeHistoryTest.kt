/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.VoipJudgeHistory.FreeDump
import com.baba.callvault.services.recording.VoipJudgeHistory.Line
import com.baba.callvault.services.recording.VoipJudgeHistory.State
import com.baba.callvault.services.recording.VoipJudgeSignal.Sig
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #579 round 3: the process-wide judge history, as pure transitions (memo, bucket, floors, retention). */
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
        repeat(4) { s = h.observe(s, playing) }          // A14+ delivers 3 or 4 identical lists per play
        assertEquals(1, s.sigSeq)
        s = h.observe(s, Sig.EMPTY)                      // stop
        assertEquals(2, s.sigSeq)
        s = h.observe(s, Sig.EMPTY)                      // release() after stop fires one more empty list
        assertEquals(2, s.sigSeq)
        s = h.observe(s, playing)                        // play again: the same piid, a new value only against the empty one
        assertEquals(3, s.sigSeq)
    }

    @Test
    fun `the memo remembers 256 answers, the oldest goes first, and a key that is used again stays`() {
        var s = State()
        for (n in 0 until 300) s = h.memoPut(s, "k$n", "a")
        assertEquals(256, s.memo.size)
        assertFalse(h.memoHas(s, "k0"))
        assertTrue(h.memoHas(s, "k44"))
        assertTrue(h.memoHas(s, "k299"))
        s = h.memoPut(s, "k44", "b")      // refreshed: now the newest
        for (n in 300 until 330) s = h.memoPut(s, "k$n", "a")
        assertTrue("a key written again is not the oldest", h.memoHas(s, "k44"))
        assertFalse(h.memoHas(s, "k45"))
        assertEquals(256, s.memo.size)
    }

    @Test
    fun `a signature that was read and is in the memo is never pulled again, however many callbacks repeat it`() {
        var s = h.observe(State(), sig(87))
        assertNotNull(h.planSignal(s, 1_000L))
        s = h.memoPut(s, s.sig.value, "answer")
        repeat(100) { assertNull(h.planSignal(s, 2_000L + it) ) }
    }

    @Test
    fun `a signature without both a call-voice player and recording is never pulled`() {
        assertNull(h.planSignal(h.observe(State(), sig(87, recs = 0)), 1_000L))
        assertNull(h.planSignal(State(), 1_000L))
    }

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
    fun `on the dump path the first new signature after an answered dump runs at once and later ones wait for the dump floor`() {
        var s = h.observe(State(), sig(1))
        s = h.judgeEnded(s, LookupKind.DUMP, nowMs = 100_000L, delayMs = 40_000L)     // answered: the next dump is not before 140 s
        assertEquals(FreeDump.ARMED, s.freeDump)
        assertEquals(140_000L, s.dumpFloorAtMs)
        s = h.observe(s, sig(2))
        val first = h.planSignal(s, 101_000L)!!
        assertEquals("the first new signature is not held by the floor", 101_000L, first.atMs)
        assertFalse(first.floorDeferred)
        assertEquals(FreeDump.SPENT, first.state.freeDump)
        val later = h.planSignal(h.observe(first.state, sig(3)), 102_000L)!!
        assertEquals("the next waits for the floor", 140_000L, later.atMs)
        assertTrue(later.floorDeferred)
    }

    @Test
    fun `a dump that gave no answer arms nothing and a live judge lifts the floor`() {
        var s = h.judgeEnded(State(), LookupKind.DUMP_NO_ANSWER, 100_000L, 20_000L)
        assertEquals(FreeDump.NOT_ARMED, s.freeDump)
        assertEquals(120_000L, s.dumpFloorAtMs)
        val held = h.planSignal(h.observe(s, sig(1)), 101_000L)!!
        assertEquals(120_000L, held.atMs)
        s = h.judgeEnded(s, LookupKind.LIVE, 110_000L, 10_000L)
        assertFalse(s.lastWasDump)
        assertEquals("the live path has no floor", 111_000L, h.planSignal(h.observe(s, sig(2)), 111_000L)!!.atMs)
    }

    @Test
    fun `a binder that threw ran no dump, so it neither sets a floor nor arms the free pull`() {
        val s = h.judgeEnded(State(), LookupKind.BINDER_THREW, 100_000L, 10_000L)
        assertEquals(0L, s.dumpFloorAtMs)
        assertEquals(FreeDump.NOT_ARMED, s.freeDump)
        assertEquals(100_000L, s.lastJudgeAtMs)
    }

    @Test
    fun `the fast tries and the gaps survive a pair that re-forms, and are fresh only after ten minutes with no candidate`() {
        var s = State(tries = 5)
        s = h.judgeEnded(s, LookupKind.DUMP, 1_000L, 10_000L)
        s = s.copy(pacer = VoipNormalModePolicy.afterSlowJudge(s.pacer, LookupKind.DUMP, "x").pacer)
        assertTrue("the gap is worth keeping", s.pacer != VoipNormalModePolicy.SlowPacer())
        s = h.candidateEnded(s, 20_000L)
        val soon = h.candidateFormed(s, 25_000L)
        assertEquals(5, soon.tries)
        assertEquals(s.pacer, soon.pacer)
        assertEquals(s.dumpFloorAtMs, soon.dumpFloorAtMs)
        val late = h.candidateFormed(s, 20_000L + VoipJudgeHistory.RETAIN_MS)
        assertEquals(0, late.tries)
        assertEquals(VoipNormalModePolicy.SlowPacer(), late.pacer)
        assertEquals(0L, late.dumpFloorAtMs)
        assertEquals("the memo and the budget are not forgotten with the gaps", s.memo, late.memo)
        assertEquals(s.bucket, late.bucket)
    }

    @Test
    fun `a host that comes back is judged at once the first time, then waits 10, 20, 40 seconds, and a long quiet makes it fresh`() {
        var s = State()
        val ats = ArrayList<Long>()
        var now = 1_000_000L
        repeat(4) {
            val plan = h.planHostBack(s, now)
            ats += plan.atMs - now
            s = plan.state
            now += 1_000L           // the next one comes a second later: a respawn loop
        }
        assertEquals(0L, ats[0])
        assertTrue("the second waits about 10 s: ${ats[1]}", ats[1] in 8_000L..10_000L)
        assertTrue("the third waits about 20 s after it: ${ats[2]}", ats[2] in 25_000L..30_000L)
        assertTrue("and the fourth about 40 s after that: ${ats[3]}", ats[3] in 60_000L..70_000L)
        val fresh = h.planHostBack(s, now + VoipJudgeHistory.HOST_BACK_RESET_MS)
        assertEquals("30 minutes with no host back", now + VoipJudgeHistory.HOST_BACK_RESET_MS, fresh.atMs)
    }

    @Test
    fun `a host that comes back while a signature was never read is judged now for a token, whatever the floor says`() {
        var s = State()
        s = h.planHostBack(s, 1_000_000L).state          // the first host back arms a 10 s floor
        s = h.observe(s, sig(9))                          // a signature appeared that no answer covers
        val plan = h.planHostBack(s, 1_001_000L)
        assertTrue(plan.pendingUnread)
        assertEquals(1_001_000L, plan.atMs)
        assertTrue("it cost a token", plan.state.bucket.creditMs < s.bucket.creditMs + 1_000L)
        val covered = h.planHostBack(h.memoPut(plan.state, s.sig.value, "a"), 1_002_000L)
        assertFalse(covered.pendingUnread)
        assertTrue("with nothing unread the floor holds it back", covered.atMs > 1_002_000L)
    }

    @Test
    fun `a host that comes back forgets the gaps of the host kinds and the dump floor, and keeps the gaps of the answers`() {
        var s = State()
        s = h.judgeEnded(s, LookupKind.DUMP_NO_ANSWER, 1_000L, 10_000L)
        s = s.copy(pacer = VoipNormalModePolicy.afterSlowJudge(s.pacer, LookupKind.DUMP_NO_ANSWER, null).pacer)
        s = s.copy(pacer = VoipNormalModePolicy.afterSlowJudge(s.pacer, LookupKind.LIVE, "k").pacer)
        val back = h.planHostBack(s, 20_000L).state
        assertEquals(0L, back.dumpFloorAtMs)
        assertEquals(10_000L, VoipNormalModePolicy.afterSlowJudge(back.pacer, LookupKind.DUMP_NO_ANSWER, null).delayMs)
        assertEquals("the live gap is untouched", 20_000L, VoipNormalModePolicy.afterSlowJudge(back.pacer, LookupKind.LIVE, "k").delayMs)
    }

    @Test
    fun `a line is admitted the first, second, fourth and eighth time, per line`() {
        var s = State()
        val admitted = ArrayList<Int>()
        for (n in 1..20) {
            val (next, ok) = h.admitLine(s, Line.UNSTABLE)
            s = next
            if (ok) admitted += n
        }
        assertEquals(listOf(1, 2, 4, 8, 16), admitted)
        assertTrue("another line has its own count", h.admitLine(s, Line.HOST_HUNG).second)
    }

    @Test
    fun `a host back with no candidate forgets the old host and spends no floor`() {
        var s = h.judgeEnded(State(), LookupKind.DUMP_NO_ANSWER, 1_000L, 10_000L)
        s = s.copy(pacer = VoipNormalModePolicy.afterSlowJudge(s.pacer, LookupKind.DUMP_NO_ANSWER, null).pacer)
        val idle = h.hostBackIdle(s)
        assertEquals(0L, idle.dumpFloorAtMs)
        assertFalse(idle.lastWasDump)
        assertEquals(10_000L, VoipNormalModePolicy.afterSlowJudge(idle.pacer, LookupKind.DUMP_NO_ANSWER, null).delayMs)
        assertEquals("the floor of the next real host back is untouched", s.hostBackNextAtMs, idle.hostBackNextAtMs)
        assertEquals(s.hostBackFloorMs, idle.hostBackFloorMs)
        assertNull(idle.lastHostBackAtMs)
    }

    @Test
    fun `a signature the last judge read and got no answer for is not pulled again by its repeats, a changed one is, and a host back judges it`() {
        var s = h.observe(State(), sig(5))
        s = h.judgeStarted(s)
        s = h.judgeEnded(s, LookupKind.BINDER_THREW, 1_000L, 10_000L)
        assertNull("the same audio again: the slow timer asks, not the callback", h.planSignal(s, 2_000L))
        s = h.observe(s, sig(6))
        assertNotNull("a new player is news", h.planSignal(s, 2_000L))
        s = h.judgeStarted(s)   // the judge read the new player
        s = h.observe(s, sig(5))
        assertNotNull("another value than the one the last judge read is news, even one seen before", h.planSignal(s, 3_000L))
        val back = h.planHostBack(h.observe(h.judgeStarted(h.observe(State(), sig(5))), sig(5)), 5_000L)
        assertTrue("a recorder that is back reads what no read has answered", back.pendingUnread)
    }
}
