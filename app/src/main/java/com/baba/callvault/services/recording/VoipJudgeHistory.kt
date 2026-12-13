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
 * What the normal-mode judge remembers across candidates, per process (BabApps #579 round 3). A pair that re-forms must not get fresh fast
 * judges, fresh gaps or a fresh budget: that is the churn the round-2 design paid for in hundreds of dumps an hour. Main thread only; every
 * transition is a pure function of a [State], so the rules are tested without a detector.
 *
 * The state is the app's own and is lost with the process: the first candidate after a restart gets its fast tries once. The recorder holds none.
 */
internal object VoipJudgeHistory {

    /** The fast tries and the gaps are forgotten after this long with no candidate. */
    const val RETAIN_MS = 600_000L

    /** The host-back floor is forgotten after this long with no host back. */
    const val HOST_BACK_RESET_MS = 1_800_000L

    const val MEMO_MAX = 256
    const val HOST_BACK_FIRST_FLOOR_MS = 10_000L
    private const val HOST_BACK_MAX_FLOOR_MS = 300_000L

    /** The lines that are admitted at the 1st, 2nd, 4th, 8th time they are reported. */
    enum class Line { BUDGET_SPENT, DUMP_FLOOR, UNSTABLE, REOPEN_FINAL, HOST_HUNG, STALE_DROP, PULLED_SIGNAL, PULLED_HOST_BACK, UNPARSED }

    /** The one pull a dump path gets that the dump floor does not hold back: the first new signature after an answered dump. */
    enum class FreeDump { NOT_ARMED, ARMED, SPENT }

    data class State(
        /** The call-voice audio the app sees now, and how many times it has changed (by value). */
        val sig: Sig = Sig.EMPTY,
        val sigSeq: Int = 0,
        /** The signature the last judge began to read, answered or not: a repeat of it is no news (a read that gave nothing is the slow timer's to ask again). */
        val triedSig: String? = null,
        /** Signature -> what its last stable read said. LRU, [MEMO_MAX]. */
        val memo: Map<String, String> = emptyMap(),
        val bucket: VoipJudgeSignal.Bucket = VoipJudgeSignal.Bucket(),
        /** Judges started since the last retention reset: the fast phase is the first [VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES]. */
        val tries: Int = 0,
        val pacer: SlowPacer = SlowPacer(),
        /** When the slow timer last judged for is due (elapsedRealtime); a candidate that re-forms waits for it. */
        val nextTimerAtMs: Long = 0L,
        val lastJudgeAtMs: Long? = null,
        /** No pull runs a dumpsys audio before this (the dump path only). */
        val dumpFloorAtMs: Long = 0L,
        val lastWasDump: Boolean = false,
        val freeDump: FreeDump = FreeDump.NOT_ARMED,
        val candidateEndedAtMs: Long? = null,
        val hostBackNextAtMs: Long = 0L,
        val hostBackFloorMs: Long = HOST_BACK_FIRST_FLOOR_MS,
        val lastHostBackAtMs: Long? = null,
        val lineCounts: Map<Line, Int> = emptyMap(),
    )

    /** Main thread only. */
    var state = State()

    fun forgetForTest() { state = State() }

    /** The app's list was read: the sequence moves only when the VALUE moved. */
    fun observe(s: State, sig: Sig): State = if (sig.value == s.sig.value) s else s.copy(sig = sig, sigSeq = s.sigSeq + 1)

    fun memoHas(s: State, key: String): Boolean = s.memo.containsKey(key)

    /** [key] was read and answered, with the audio unchanged from start to end of the read. */
    fun memoPut(s: State, key: String, answer: String): State {
        val next = LinkedHashMap(s.memo)
        next.remove(key)
        next[key] = answer
        while (next.size > MEMO_MAX) next.remove(next.keys.first())
        return s.copy(memo = next)
    }

    /** A candidate formed: ten minutes after the last one ended, the fast tries and the gaps start over. */
    fun candidateFormed(s: State, nowMs: Long): State {
        val ended = s.candidateEndedAtMs ?: return s
        val fresh = if (nowMs - ended >= RETAIN_MS) s.copy(tries = 0, triedSig = null, pacer = SlowPacer(), nextTimerAtMs = 0L, dumpFloorAtMs = 0L, lastWasDump = false) else s
        return fresh.copy(candidateEndedAtMs = null)
    }

    fun candidateEnded(s: State, nowMs: Long): State = s.copy(candidateEndedAtMs = nowMs)

    fun judgeStarted(s: State): State = s.copy(tries = s.tries + 1, triedSig = s.sig.value)

    /**
     * A judge's lookup ended with [kind]. [delayMs] is the wait the pacer put before the next judge (null: a fast-phase judge, no wait of the
     * pacer's). A dump that ran sets the floor; one that answered arms the free pull; a binder that threw ran no dump, so it sets neither.
     */
    fun judgeEnded(s: State, kind: LookupKind, nowMs: Long, delayMs: Long?): State {
        var n = s.copy(lastJudgeAtMs = nowMs)
        if (delayMs != null) n = n.copy(nextTimerAtMs = nowMs + delayMs)
        if (kind == LookupKind.NONE) return n
        n = n.copy(lastWasDump = kind != LookupKind.LIVE)
        if ((kind == LookupKind.DUMP || kind == LookupKind.DUMP_NO_ANSWER) && delayMs != null) n = n.copy(dumpFloorAtMs = nowMs + delayMs)
        if (kind == LookupKind.DUMP && n.freeDump == FreeDump.NOT_ARMED) n = n.copy(freeDump = FreeDump.ARMED)
        return n
    }

    /** A slow judge ended: the wait before the next one (per kind), and the state with it. */
    fun afterSlowJudge(s: State, kind: LookupKind, answerKey: String?, nowMs: Long): Pair<State, Long> {
        val paced = VoipNormalModePolicy.afterSlowJudge(s.pacer, kind, answerKey)
        return judgeEnded(s.copy(pacer = paced.pacer), kind, nowMs, paced.delayMs) to paced.delayMs
    }

    /** [atMs]: when the pulled judge may run. */
    data class SignalPlan(val state: State, val atMs: Long, val budgetDeferred: Boolean, val floorDeferred: Boolean)

    /**
     * A callback came with the current signature. Null: nothing to pull. A repeat of a signature that was read NEVER pulls, answered or not (its
     * audio inputs are a function of the piids and sessions; what is not is the slow timer's and the host's). A new pair signature takes a token;
     * on the dump path it also waits for the dump floor, except the first one after an answered dump.
     */
    fun planSignal(s: State, nowMs: Long): SignalPlan? {
        if (!s.sig.pullWorthy || memoHas(s, s.sig.value) || s.sig.value == s.triedSig) return null
        val token = VoipJudgeSignal.reserve(s.bucket, nowMs)
        var next = s.copy(bucket = token.bucket)
        var at = token.readyAtMs
        var floorDeferred = false
        if (s.lastWasDump) {
            if (s.freeDump == FreeDump.ARMED) next = next.copy(freeDump = FreeDump.SPENT)
            else if (s.dumpFloorAtMs > at) { at = s.dumpFloorAtMs; floorDeferred = true }
        }
        return SignalPlan(next, at, budgetDeferred = token.readyAtMs > nowMs, floorDeferred = floorDeferred)
    }

    data class HostBackPlan(val state: State, val atMs: Long, val pendingUnread: Boolean)

    /**
     * A fresh recorder binder, with a candidate waiting. A signature that was never read (the host was away when it appeared) is judged now,
     * for a token. Otherwise the judge waits on a floor that doubles across host backs (10, 20, 40 ... 300 s) and is forgotten after 30 quiet
     * minutes, so a recorder that respawns in a loop cannot storm. A new binder is asked the live lists first: the dump floor and the host-kind
     * gaps of the old one are forgotten.
     */
    fun planHostBack(s: State, nowMs: Long): HostBackPlan {
        var n = hostBackIdle(s)
        val last = n.lastHostBackAtMs
        if (last != null && nowMs - last >= HOST_BACK_RESET_MS) n = n.copy(hostBackNextAtMs = 0L, hostBackFloorMs = HOST_BACK_FIRST_FLOOR_MS)
        val pending = n.sig.pullWorthy && !memoHas(n, n.sig.value)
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

    /** A fresh binder with nothing waiting for it: only what belonged to the old binder is forgotten, the floor is not spent. */
    fun hostBackIdle(s: State): State = s.copy(
        pacer = VoipNormalModePolicy.forgetHostGaps(s.pacer),
        dumpFloorAtMs = 0L,
        lastWasDump = false,
        lineCounts = s.lineCounts - Line.HOST_HUNG,
    )

    /** Whether the [line] is written now: the 1st, 2nd, 4th, 8th ... time it is reported. */
    fun admitLine(s: State, line: Line): Pair<State, Boolean> {
        val n = (s.lineCounts[line] ?: 0) + 1
        return s.copy(lineCounts = s.lineCounts + (line to n)) to (n and (n - 1) == 0)
    }
}
