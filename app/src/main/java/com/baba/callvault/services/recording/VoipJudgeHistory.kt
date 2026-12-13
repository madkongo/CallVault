/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.VoipJudgeSignal.Sig
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipNormalModePolicy.SlowPacer

/**
 * What the normal-mode judge remembers across candidates, per process (BabApps #579 rounds 3 and 4). A pair that re-forms must not get
 * fresh gaps or a fresh budget for its LATER judges; its FIRST judge is never held back by any of this (round 4, I1). Main thread only; every
 * transition is a pure function of a [State], so the rules are tested without a detector.
 *
 * The state is the app's own and is lost with the process. The recorder holds none.
 */
internal object VoipJudgeHistory {

    /** The fast tries, the gaps, the memo and the free-dump count are forgotten after this long with no candidate. */
    const val RETAIN_MS = 600_000L

    /** The host-back floor is forgotten after this long with no host back. */
    const val HOST_BACK_RESET_MS = 1_800_000L

    const val MEMO_MAX = 256

    /** A memo entry answers for this long (I5). */
    const val MEMO_TTL_MS = 600_000L

    const val HOST_BACK_FIRST_FLOOR_MS = 10_000L
    private const val HOST_BACK_MAX_FLOOR_MS = 300_000L

    /** The least a dump that ran holds the next one back (D6): a failed first dump on SDK 30/31 retries after about 10 s, not 1.5 s. */
    const val DUMP_FLOOR_MIN_MS = 10_000L

    /** A first judge whose dump would wait longer than this for the floor may dump at once (I3), [FREE_DUMPS_PER_HOUR] times an hour. */
    const val FREE_DUMP_MIN_WAIT_MS = 10_000L
    const val FREE_DUMPS_PER_HOUR = 12
    private const val HOUR_MS = 3_600_000L

    /** The judge's always-on lines (I8): at most this many a day for all their keys together; the rest are counted and the count is said. */
    const val LINES_PER_DAY = 200
    private const val DAY_MS = 86_400_000L

    /** Unknown player state words said once each, this many at most per process (I6, D5). */
    const val UNKNOWN_WORDS_MAX = 16

    /** The judge's always-on lines, each admitted 1st, 2nd, 4th, 8th ... time within a candidate, and under the daily cap. */
    enum class Line {
        BUDGET_SPENT, DUMP_FLOOR, UNSTABLE, REOPEN_FINAL, HOST_HUNG, STALE_DROP, PULLED_SIGNAL, PULLED_HOST_BACK, UNPARSED,
        UNKNOWN_STATE, FREE_DUMP_CAP, TEL_GATE_UNREAD,
    }

    /** One memo answer and when it was stored. */
    data class MemoEntry(val answer: String, val atMs: Long)

    data class State(
        /** The call-voice audio the app sees now, and how many times it has changed (by value). */
        val sig: Sig = Sig.EMPTY,
        val sigSeq: Int = 0,
        /** The signature the last lookup began to read (set after the host and busy checks, I4a). A pull never repeats it. */
        val triedSig: String? = null,
        /** The signature whose failed read had its one retry (I4b): a second failure of it waits for the slow timer. */
        val retriedSig: String? = null,
        /** Signature -> its last stable AUDIO-ONLY answer (I5). LRU, [MEMO_MAX], each entry good for [MEMO_TTL_MS]. */
        val memo: Map<String, MemoEntry> = emptyMap(),
        val bucket: VoipJudgeSignal.Bucket = VoipJudgeSignal.Bucket(),
        /** Judges started since the last retention reset: how fast a racy missing side is judged again. */
        val tries: Int = 0,
        val pacer: SlowPacer = SlowPacer(),
        /** When the slow timer's next judge is due (elapsedRealtime); a memo answer waits for it. */
        val nextTimerAtMs: Long = 0L,
        val lastJudgeAtMs: Long? = null,
        /** No dump runs before this (D6: set by every dump that ran). */
        val dumpFloorAtMs: Long = 0L,
        val lastWasDump: Boolean = false,
        /** When the free dumps of the last hour ran (I3), at most [FREE_DUMPS_PER_HOUR]. */
        val freeDumpTimes: List<Long> = emptyList(),
        val candidateEndedAtMs: Long? = null,
        val hostBackNextAtMs: Long = 0L,
        val hostBackFloorMs: Long = HOST_BACK_FIRST_FLOOR_MS,
        val lastHostBackAtMs: Long? = null,
        /** The dump slot of the binder whose dump hung (I9); null when none did. */
        val hungBinder: String? = null,
        /** The daily line cap (I8): when the day began, lines written in it, and lines not written since the last one that was. */
        val dayStartMs: Long? = null,
        val dayLines: Int = 0,
        val unsaid: Int = 0,
        val unknownWordsSaid: Set<String> = emptySet(),
    )

    /** Main thread only. */
    var state = State()

    fun forgetForTest() { state = State() }

    /** The app's list was read: the sequence moves only when the VALUE moved. */
    fun observe(s: State, sig: Sig): State = if (sig.value == s.sig.value) s else s.copy(sig = sig, sigSeq = s.sigSeq + 1)

    /** The memo's answer for [key], when it has one younger than [MEMO_TTL_MS]. */
    fun memoAnswer(s: State, key: String, nowMs: Long): String? = s.memo[key]?.takeIf { nowMs - it.atMs < MEMO_TTL_MS }?.answer

    fun memoHas(s: State, key: String, nowMs: Long): Boolean = memoAnswer(s, key, nowMs) != null

    /** [key] was read and answered [verdict], with the audio unchanged from start to end of the read. Only an audio-only verdict is kept (I5). */
    fun memoPut(s: State, key: String, verdict: VoipNormalModePolicy.Verdict, nowMs: Long): State {
        if (verdict !in VoipNormalModePolicy.AUDIO_ONLY_VERDICTS) return s
        val next = LinkedHashMap<String, MemoEntry>()
        for ((k, v) in s.memo) if (k != key && nowMs - v.atMs < MEMO_TTL_MS) next[k] = v
        next[key] = MemoEntry(verdict.name, nowMs)
        while (next.size > MEMO_MAX) next.remove(next.keys.first())
        return s.copy(memo = next)
    }

    /** A candidate formed: ten minutes after the last one ended, the tries, the gaps, the memo and the free dumps start over. */
    fun candidateFormed(s: State, nowMs: Long): State {
        val ended = s.candidateEndedAtMs ?: return s
        val fresh = if (nowMs - ended >= RETAIN_MS) {
            s.copy(
                tries = 0, triedSig = null, retriedSig = null, pacer = SlowPacer(), nextTimerAtMs = 0L, dumpFloorAtMs = 0L, lastWasDump = false,
                memo = emptyMap(), freeDumpTimes = emptyList(),
            )
        } else s
        return fresh.copy(candidateEndedAtMs = null)
    }

    fun candidateEnded(s: State, nowMs: Long): State = s.copy(candidateEndedAtMs = nowMs)

    /** A lookup started reading [sigValue] (after the host and busy checks). */
    fun judgeStarted(s: State, sigValue: String = s.sig.value): State = s.copy(tries = s.tries + 1, triedSig = sigValue)

    /** A failed read of [sigValue]: whether it gets its one retry (I4b), and the state that records it was used. */
    fun takeRetry(s: State, sigValue: String, nowMs: Long): Pair<State, Boolean> {
        if (s.retriedSig == sigValue) return s to false
        return s.copy(retriedSig = sigValue, bucket = VoipJudgeSignal.take(s.bucket, nowMs)) to true
    }

    /** The first judge of a candidate takes a token when one is there and never waits for one (I1). */
    fun firstJudgeToken(s: State, nowMs: Long): State = s.copy(bucket = VoipJudgeSignal.take(s.bucket, nowMs))

    /**
     * A judge's lookup ended with [kind]. [delayMs]: the pacer's wait before the next judge (null: no wait of the pacer's). A dump that ran
     * (answered or not) sets the floor to now + max([DUMP_FLOOR_MIN_MS], that kind's gap) (D6); a binder that threw ran no dump.
     */
    fun judgeEnded(s: State, kind: LookupKind, nowMs: Long, delayMs: Long?): State {
        var n = s.copy(lastJudgeAtMs = nowMs)
        if (delayMs != null) n = n.copy(nextTimerAtMs = nowMs + delayMs)
        if (kind == LookupKind.NONE) return n
        n = n.copy(lastWasDump = kind != LookupKind.LIVE)
        if (kind == LookupKind.DUMP || kind == LookupKind.DUMP_NO_ANSWER) {
            // C2: a dump outside the slow phase grows its kind's gap too; a slow judge's gap was grown by its pacer ([delayMs] set).
            if (delayMs == null) n = n.copy(pacer = VoipNormalModePolicy.growDumpGap(n.pacer, kind))
            n = n.copy(dumpFloorAtMs = nowMs + maxOf(DUMP_FLOOR_MIN_MS, n.pacer.gaps[kind] ?: 0L))
        }
        return n
    }

    /** A slow judge ended: the wait before the next one (per kind), whether it used one of the candidate's gap resets, and the state with it. */
    fun afterSlowJudge(s: State, kind: LookupKind, answerKey: String?, nowMs: Long, resetsUsed: Int): Triple<State, Long, Boolean> {
        val paced = VoipNormalModePolicy.afterSlowJudge(s.pacer, kind, answerKey, resetsUsed)
        return Triple(judgeEnded(s.copy(pacer = paced.pacer), kind, nowMs, paced.delayMs), paced.delayMs, paced.usedReset)
    }

    /** May a dump run now? [FREE]: a first judge's free dump (I3); [DEFER]: not before [atMs] ([capFull]: the free dumps of the hour are spent). */
    sealed interface DumpPermit {
        object NOW : DumpPermit
        object FREE : DumpPermit
        data class DEFER(val atMs: Long, val capFull: Boolean) : DumpPermit
    }

    fun freeDumpsInHour(s: State, nowMs: Long): Int = s.freeDumpTimes.count { nowMs - it < HOUR_MS }

    /** Whether a dump may run now ([firstJudgeFree]: this is the first judge of its candidate and its free dump is unused). */
    fun dumpPermit(s: State, nowMs: Long, firstJudgeFree: Boolean): DumpPermit {
        val wait = s.dumpFloorAtMs - nowMs
        if (wait <= 0L) return DumpPermit.NOW
        if (!firstJudgeFree || wait <= FREE_DUMP_MIN_WAIT_MS) return DumpPermit.DEFER(s.dumpFloorAtMs, capFull = false)
        if (freeDumpsInHour(s, nowMs) >= FREE_DUMPS_PER_HOUR) return DumpPermit.DEFER(s.dumpFloorAtMs, capFull = true)
        return DumpPermit.FREE
    }

    /** A free dump ran. */
    fun freeDumpSpent(s: State, nowMs: Long): State = s.copy(freeDumpTimes = (s.freeDumpTimes.filter { nowMs - it < HOUR_MS } + nowMs).takeLast(FREE_DUMPS_PER_HOUR))

    /** [atMs]: when the pulled judge may run. */
    data class SignalPlan(val state: State, val atMs: Long, val budgetDeferred: Boolean, val floorDeferred: Boolean)

    /**
     * A callback came with the current signature, for a LATER judge. Null: nothing to pull. A signature the memo answers, or the last lookup
     * began to read, never pulls (I4). A new pair signature reserves a token (at most one token away, I2); on the dump path it also waits for
     * the dump floor.
     */
    fun planSignal(s: State, nowMs: Long): SignalPlan? {
        if (!s.sig.pullWorthy || memoHas(s, s.sig.value, nowMs) || s.sig.value == s.triedSig) return null
        val token = VoipJudgeSignal.reserve(s.bucket, nowMs)
        var at = token.readyAtMs
        var floorDeferred = false
        if (s.lastWasDump && s.dumpFloorAtMs > at) { at = s.dumpFloorAtMs; floorDeferred = true }
        return SignalPlan(s.copy(bucket = token.bucket), at, budgetDeferred = token.readyAtMs > nowMs, floorDeferred = floorDeferred)
    }

    /** An unspent reservation goes back (I2). */
    fun refund(s: State, nowMs: Long): State = s.copy(bucket = VoipJudgeSignal.refund(s.bucket, nowMs))

    data class HostBackPlan(val state: State, val atMs: Long, val pendingUnread: Boolean)

    /**
     * A fresh recorder binder, with a candidate waiting ([currentSlot]: the new binder's dump slot). The memo is forgotten (I5), so a pair
     * signature is pending and is judged for a reserved token (at most one token away: a later judge). The dump floor is NOT forgotten (I7):
     * the judge's dump waits for it. Without a pending signature the judge waits on a floor that doubles across host backs (10, 20 ... 300 s).
     */
    fun planHostBack(s: State, nowMs: Long, currentSlot: String?, slotStillHung: Boolean): HostBackPlan {
        var n = hostBackIdle(s, currentSlot, slotStillHung)
        val last = n.lastHostBackAtMs
        if (last != null && nowMs - last >= HOST_BACK_RESET_MS) n = n.copy(hostBackNextAtMs = 0L, hostBackFloorMs = HOST_BACK_FIRST_FLOOR_MS)
        val pending = n.sig.pullWorthy
        val at: Long
        if (pending) {
            val token = VoipJudgeSignal.reserve(n.bucket, nowMs)
            n = n.copy(bucket = token.bucket)
            at = token.readyAtMs
        } else {
            at = maxOf(nowMs, n.hostBackNextAtMs)
        }
        n = n.copy(
            hostBackNextAtMs = at + n.hostBackFloorMs,
            hostBackFloorMs = minOf(n.hostBackFloorMs * 2, HOST_BACK_MAX_FLOOR_MS),
            lastHostBackAtMs = nowMs,
        )
        return HostBackPlan(n, at, pending)
    }

    /**
     * A fresh binder: the memo goes (its answers were the old host's), the presence gaps of the old host go, the dump floor and the dump gaps
     * stay (I7, D3). When the binder is the one whose dump still hangs (I9), nothing of the pacer is forgotten.
     */
    fun hostBackIdle(s: State, currentSlot: String? = null, slotStillHung: Boolean = false): State {
        val hung = currentSlot != null && currentSlot == s.hungBinder && slotStillHung
        return s.copy(
            pacer = if (hung) s.pacer else VoipNormalModePolicy.forgetHostGaps(s.pacer),
            memo = emptyMap(),
            hungBinder = if (hung) s.hungBinder else null,
        )
    }

    /** The dump of binder [slot] did not answer in time or found its slot taken (I9). */
    fun dumpHung(s: State, slot: String?): State = if (slot == null) s else s.copy(hungBinder = slot)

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
