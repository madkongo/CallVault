/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallCandidatesAnswer.Epoch
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines

/** Process lifetime only. Main thread owns all transitions. */
internal object VoipJudgeHistory {
    const val MEMO_TTL_MS = 600_000L
    const val MIN_F_GAP_MS = 5_000L
    const val HOUR_MS = 3_600_000L
    const val HOURLY_LIMIT = 720
    const val DAY_MS = 86_400_000L
    const val LINES_PER_DAY = 200
    const val UNKNOWN_WORDS_MAX = 16
    data class MemoEntry(val packages: Set<String>, val epoch: Epoch, val atMs: Long)
    data class Hour(
        val owners: Int = 0, val dumps: Int = 0, val skipped: Int = 0, val telecom: Int = 0, val polls: Int = 0,
        val new: Int = 0, val joined: Int = 0, val marks: Int = 0, val host: Int = 0, val epoch: Int = 0,
    ) {
        fun line() = SafeLine.of(VoipJudgeLines.DET_JUDGE_HOUR, Arg.count(owners), Arg.count(dumps), Arg.count(skipped),
            Arg.count(telecom), Arg.count(polls), Arg.count(new), Arg.count(joined), Arg.count(marks), Arg.count(host), Arg.count(epoch))
    }

    // A detector restart alone is not evidence that either side went away.
    data class Progress(val spent: Int, val next: Long, val slow: Long, val floor: Long, val pacer: VoipNormalModePolicy.SlowPacer)

    data class State(
        val sig: VoipJudgeSignal.Sig = VoipJudgeSignal.Sig.EMPTY, val sigSeq: Int = 0,
        val memo: Map<String, MemoEntry> = emptyMap(),
        val bucket: VoipJudgeSignal.Bucket = VoipJudgeSignal.Bucket(),
        val lastFStartAtMs: Long? = null, val dayStartMs: Long? = null, val dayLines: Int = 0,
        val unsaid: Int = 0, val unknownWordsSaid: Set<String> = emptySet(),
        val hour: Hour = Hour(), val hourStart: Long? = null, val lastEpochLine: Long? = null,
        val collapsed: Int = 0, val lastDecision: String? = null,
        val piids: Set<Int> = emptySet(), val highest: Int = -1,
        val epoch: Epoch? = null,
        val dispatches: List<Long> = emptyList(),
        val paused: Progress? = null,
    )

    fun eligibleAt(s: State, first: Boolean): Long {
        val times = s.dispatches
        val interval = times.lastOrNull()?.plus(VoipNormalModePolicy.JUDGE_RETRY_MS) ?: 0L
        if (first || times.size < HOURLY_LIMIT) return interval
        return maxOf(interval, times[times.size - HOURLY_LIMIT] + HOUR_MS)
    }

    @Volatile var state = State() // Accepted cleanup checks the immutable sequence off main.
    fun forgetForTest() { state = State() }

    fun observe(s: State, sig: VoipJudgeSignal.Sig) = if (sig.value == s.sig.value) s else s.copy(sig = sig, sigSeq = s.sigSeq + 1)

    fun memo(s: State, sig: String, now: Long) = s.memo[sig]?.takeIf { now - it.atMs < MEMO_TTL_MS }

    fun put(s: State, sig: String, entry: MemoEntry): State =
        s.copy(memo = ((s.memo - sig) + (sig to entry)).toList().takeLast(256).toMap())

    /** Under the daily cap (I8)? The state, whether the line is written, and how many lines were not written before it (said with it). */
    fun admitDaily(s: State, nowMs: Long): Triple<State, Boolean, Int> {
        val start = s.dayStartMs
        val day = if (start == null || nowMs - start >= DAY_MS) s.copy(dayStartMs = nowMs, dayLines = 0) else s
        if (day.dayLines >= LINES_PER_DAY) return Triple(day.copy(unsaid = day.unsaid + 1), false, 0)
        return Triple(day.copy(dayLines = day.dayLines + 1, unsaid = 0), true, day.unsaid)
    }

    /** A line that the per-candidate gate kept back: counted, and said with the next one written. */
    fun notSaid(s: State): State = s.copy(unsaid = s.unsaid + 1)

    /** The unknown state words not said yet this process (I6), within [UNKNOWN_WORDS_MAX]. */
    fun newUnknownWords(s: State, words: Set<String>): Pair<State, List<String>> {
        val fresh = words.filter { it !in s.unknownWordsSaid }.take(maxOf(0, UNKNOWN_WORDS_MAX - s.unknownWordsSaid.size))
        return s.copy(unknownWordsSaid = s.unknownWordsSaid + fresh) to fresh
    }
}
