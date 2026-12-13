/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.VoipJudgeHistory.MemoEntry
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipNormalModePolicy.SlowPacer
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #579 round 4, T-I1, T-I4 and I1b: the first judge of a new candidate starts within HOLD_MS + 1.5 s of the candidate forming, from
 * every history state (the bucket, the dump floor, the gaps, the memo, the tried signature, a lookup already running). The real detector, a
 * fake host, simulated time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeStartBoundTest : VoipJudgeRigBase() {

    private val startBoundMs = VoipNormalModePolicy.HOLD_MS + 1_500L
    private val readsAt: MutableList<Long> = Collections.synchronizedList(ArrayList())

    /** A live read that records when it started and answers [answer]. */
    private fun timedLive(answer: () -> String?): () -> String? = { readsAt += now(); answer() }

    /**
     * Applies [before] to the history, forms the candidate, applies [history] while it holds, and returns how long after forming its first
     * read started. [before] is what a candidate forms into (the start bound must ignore it when it places the first judge).
     */
    private fun firstReadAfterForming(before: () -> Unit = {}, history: () -> Unit = {}): Long {
        before()
        val formed = now()
        players(1); recordings(10)
        run(250, stepMs = 250)
        history()
        run(10_000, stepMs = 100) { readsAt.isNotEmpty() }
        assertTrue("no judge ran\n${diag()}", readsAt.isNotEmpty())
        return readsAt.first() - formed
    }

    private fun assertBound(took: Long) = assertTrue("first judge $took ms after the candidate formed (bound $startBoundMs)\n${diag()}", took <= startBoundMs)

    @Test
    fun `T-I1 an empty bucket after thirty minutes of churn does not delay the first judge`() {
        host(live = timedLive { lineLive })
        startDetector()
        assertBound(firstReadAfterForming(before = {
            VoipJudgeHistory.state = VoipJudgeHistory.state.copy(bucket = VoipJudgeSignal.Bucket(creditMs = 0L, atMs = now()))
        }))
        run(2_000, stepMs = 100) { detected() }
        assertTrue(diag(), detected())
    }

    @Test
    fun `T-I1 slow gaps of 300 s and a slow timer due in 300 s do not delay the first judge`() {
        host(live = timedLive { lineLive })
        startDetector()
        val grown = LookupKind.values().associateWith { 300_000L }
        assertBound(firstReadAfterForming(before = {
            VoipJudgeHistory.state = VoipJudgeHistory.state.copy(
                tries = 50, pacer = SlowPacer(grown, emptyMap()), nextTimerAtMs = now() + 300_000L, lastJudgeAtMs = now(),
            )
        }))
    }

    @Test
    fun `T-I1 a dump floor 300 s away does not delay the first judge, and its free dump records the call`() {
        host(live = timedLive { oldRecorderLive }, dump = { lineDump })
        startDetector()
        assertBound(firstReadAfterForming {
            VoipJudgeHistory.state = VoipJudgeHistory.state.copy(dumpFloorAtMs = now() + 300_000L, lastWasDump = true)
        })
        run(3_000, stepMs = 100) { detected() }
        assertTrue("the first judge dumps at once (I3)\n${diag()}", detected())
        assertEquals(1, dumpCalls.get())
    }

    @Test
    fun `T-I1 with the free dumps of the hour spent the first judge still starts on time and only its dump waits, said`() {
        host(live = timedLive { oldRecorderLive }, dump = { lineDump })
        startDetector()
        assertBound(firstReadAfterForming {
            val now = now()
            VoipJudgeHistory.state = VoipJudgeHistory.state.copy(
                dumpFloorAtMs = now + 300_000L, lastWasDump = true, freeDumpTimes = List(VoipJudgeHistory.FREE_DUMPS_PER_HOUR) { now - it },
            )
        })
        run(1_000, stepMs = 100)
        assertEquals("the dump waits for its floor", 0, dumpCalls.get())
        assertTrue("the cap is said:\n${log()}", log().contains("early dumps are spent"))
    }

    @Test
    fun `T-I1 a NO_TELECOM_CALL left in the memo is not a judge, the first judge runs`() {
        host(live = timedLive { lineLive })
        startDetector()
        assertBound(firstReadAfterForming {
            val s = VoipJudgeHistory.state
            VoipJudgeHistory.state = s.copy(memo = mapOf(s.sig.value to MemoEntry("NO_TELECOM_CALL", now())))
        })
    }

    @Test
    fun `T-I1 a tried and retried signature equal to the new one does not delay the first judge`() {
        host(live = timedLive { lineLive })
        startDetector()
        assertBound(firstReadAfterForming {
            val s = VoipJudgeHistory.state
            VoipJudgeHistory.state = s.copy(triedSig = s.sig.value, retriedSig = s.sig.value)
        })
    }

    @Test
    fun `T-I1 the same audio re-forms after a read that gave no answer, and its new candidate is judged on time`() {
        var live: String? = null
        host(live = timedLive { live })
        startDetector()
        players(1); recordings(10)
        run(20_000, stepMs = 250)
        assertTrue(diag(), readsAt.isNotEmpty())
        players(); recordings()
        run(20_000, stepMs = 250)
        readsAt.clear()
        live = lineLive
        assertBound(firstReadAfterForming())
        run(2_000, stepMs = 100) { detected() }
        assertTrue(diag(), detected())
    }

    @Test
    fun `T-I1 LOOKUP_BUSY, a lookup of the last candidate still running holds the first judge only until it ends, then 300 ms at most`() {
        var hold = true
        var busyEndedAt = 0L
        val slowRead = dumpTakes(4_000L) { lineRecordingOnly }
        host(live = { readsAt += now(); if (hold) slowRead().also { busyEndedAt = now() } else lineLive })
        startDetector()
        players(1); recordings(10)
        run(2_250, stepMs = 250)          // the first candidate's read started at its confirm (2 s) and runs for 4 s
        assertEquals(1, readsAt.size)
        hold = false
        players(); recordings()
        run(250, stepMs = 250)
        val formed = now()
        players(2); recordings(11)
        run(10_000, stepMs = 100) { readsAt.size >= 2 }
        assertTrue(diag(), readsAt.size >= 2 && busyEndedAt > 0L)
        // The busy read began at the first confirm, 2 s after the first candidate formed, and lasts 4 s: it ends 3.5 s after this one formed.
        val busyEndsAfterForming = busyEndedAt - formed
        assertTrue("the busy read ended $busyEndsAfterForming ms after forming\n${diag()}", busyEndsAfterForming in 3_400L..3_700L)
        assertTrue("first judge ${readsAt[1] - busyEndedAt} ms after the busy read ended (bound 300 ms)\n${diag()}", readsAt[1] - busyEndedAt <= 300L)
    }

    @Test
    fun `I1b a signature the memo answers with an audio-only verdict costs no judge when its candidate forms again`() {
        host(live = timedLive { otherLive })
        startDetector()
        players(1); recordings(10)
        run(10_000, stepMs = 250)
        assertTrue("the other app's pair is judged final: ${log()}", log().contains("allowList=no match"))
        val judged = readsAt.size
        players(); recordings()
        run(1_000, stepMs = 250)
        players(1); recordings(10)
        run(10_000, stepMs = 250)
        assertEquals("the memo answered: no new read\n${diag()}", judged, readsAt.size)
    }

    @Test
    fun `I1b a candidate started on a memo hit still gets the slow timer's real reads, the memo answers its first judge only`() {
        host(live = timedLive { lineLive })
        startDetector()
        val formed = now()
        players(1); recordings(10)
        run(250, stepMs = 250)
        val s = VoipJudgeHistory.state
        VoipJudgeHistory.state = s.copy(memo = mapOf(s.sig.value to MemoEntry(VoipNormalModePolicy.Verdict.NO_VOICE_PLAYER.name, now())))
        run(30_000, stepMs = 250) { readsAt.isNotEmpty() }
        assertTrue("the slow timer read the audio after the memo's answer\n${diag()}", readsAt.isNotEmpty())
        val first = readsAt.first() - formed
        assertTrue("the memo answered the first judge: the first read is the slow timer's ($first ms)\n${diag()}", first >= VoipNormalModePolicy.JUDGE_SLOW_RETRY_MS)
        run(2_000, stepMs = 100) { detected() }
        assertTrue(diag(), detected())
    }

    @Test
    fun `T-I4 a first read with no answer gets exactly one retry 1500 ms later, then waits for the slow timer`() {
        host(live = timedLive { null }, dump = { null })
        startDetector()
        players(1); recordings(10)
        run(9_000, stepMs = 100)
        assertEquals("the read and its one retry\n${diag()}", 2, readsAt.size)
        val gap = readsAt[1] - readsAt[0]
        assertTrue("the retry came $gap ms later", gap in 1_400L..1_700L)
        run(12_000, stepMs = 250)
        assertTrue("then the slow timer asks again: ${readsAt.size}", readsAt.size >= 3)
    }
}
