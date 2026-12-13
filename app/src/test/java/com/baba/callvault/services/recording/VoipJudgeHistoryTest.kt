/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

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

    @Test fun memoLifetimeAndEpoch() {
        val epoch = CallCandidatesAnswer.Epoch(CallCandidatesAnswer.Seen.READ, "a", 0)
        val entry = VoipJudgeHistory.MemoEntry(setOf("a.b"), epoch, 100)
        var s = State()
        repeat(256) { s = h.put(s, it.toString(), entry) }
        s = h.put(s, "0", entry)
        s = h.put(s, "256", entry)
        assertEquals(256, s.memo.size)
        assertNull(s.memo["1"])
        assertEquals(entry, h.memo(s, "0", 600099))
        assertNull(h.memo(s, "0", 600100))
    }
}
