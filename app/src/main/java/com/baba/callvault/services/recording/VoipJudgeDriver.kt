/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.SystemClock
import com.baba.callvault.services.recording.VoipJudgeHistory.DumpPermit
import com.baba.callvault.services.recording.VoipJudgeHistory.Line
import com.baba.callvault.services.recording.VoipJudgeSignal.Sig
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipNormalModePolicy.PullReason
import com.baba.callvault.utils.safelog.SafeLine

/**
 * The normal-mode judge's drive (BabApps #579 rounds 3 and 4): when the next judge runs, what pulls it forward, and what is remembered between
 * judges. One per detector, main thread only. [VoipCallDetector] keeps the candidate (its audio, its tap, its lookup thread) and asks this for
 * every decision about time; the process-wide memory is [VoipJudgeHistory].
 *
 * THE START BOUND (round 4, I1): the first judge of every candidate runs [VoipNormalModePolicy.HOLD_MS] after it formed, whatever the history
 * holds (bucket, floor, gaps, memo, tried signatures). Only a lookup that is already running holds it, until that lookup ends. The rate limits
 * shape the LATER judges and the pulls only; the first judge's dump obeys the dump floor, the judge itself never waits for it.
 */
internal class VoipJudgeDriver(private val clock: VoipJudgeClock, private val record: (SafeLine) -> Unit) {

    /** What the detector knows of its candidate when it asks. */
    class View(
        val live: Boolean,
        val callActive: Boolean,
        val lookupBusy: Boolean,
        /** A judge is waiting for the running lookup (it runs at once when that ends). */
        val judgeWaiting: Boolean,
        val judged: Boolean,
        val sinceMs: Long,
    )

    /** What a lookup was started under: its candidate, and the call audio it was asked about. */
    class Tag(val generation: Int, val seq: Int, val sig: String)

    /** How the lookup about to start may read: [dumpAllowed]; [free] spends the candidate's free dump if a dump runs; else [deferAtMs] holds it. */
    class LookupPlan(val dumpAllowed: Boolean, val free: Boolean, val deferAtMs: Long?, val capFull: Boolean)

    /** The candidate's last judge was final: only new call audio re-opens it. */
    var final = false
        private set

    // ---- the candidate's own state (reset when one forms) ----
    /** The first confirm of this candidate ran: pulls may bring judges forward from now on. */
    private var firstDone = false
    /** Lookups this candidate started: the first takes a token without waiting and may use the free dump (I1, I3). */
    private var lookupsStarted = 0
    private var freeDumpUnused = true
    /** A token is reserved for a pull that is posted and has not run (I2: it goes back if the pull never runs). */
    private var reserved = false
    /** The memo answered this candidate's first judge (I1b, R1 row 2): it answers once; the next judge is a real read. */
    private var memoUsed = false
    /** The call-voice pair signature this candidate was last seen with (C1: a flap with the same one is the same candidate). */
    private var pairSig: String? = null
    /** The candidate that just ended, kept for [FLAP_COALESCE_MS] (C1). */
    private var parked: Parked? = null

    /** What a candidate that ended keeps for a flap that brings its audio back (C1): its pacing, its memo use and its line gate. */
    private class Parked(
        val endedAtMs: Long, val sig: String, val final: Boolean, val dueAtMs: Long?, val detectorTries: Int,
        val lookupsStarted: Int, val freeDumpUnused: Boolean, val memoUsed: Boolean, val gapResets: Int,
        val lineCounts: Map<Line, Int>, val ownersGate: VoipNormalModePolicy.JudgeLogGate, val hostMissingSaid: Boolean,
    )
    private var gapResets = 0
    private var lineCounts: Map<Line, Int> = emptyMap()
    /** Keeps the judge's owners lines for one candidate to changes and a few "still checking" lines (merge gate). */
    private var ownersGate = VoipNormalModePolicy.JudgeLogGate()
    /** "Recorder host not connected" was said for this candidate already (BabApps #325: once per episode, not once per judge try). */
    private var hostMissingSaid = false

    /** A pulled judge is posted (or the timer is due sooner): it reads the latest audio, so a second pull would only spend a token. */
    private var signalPending = false
    private var hostBackPending = false

    private fun nowMs() = SystemClock.elapsedRealtime()

    companion object {
        /** The detector's debug tag: the owners lines the gate keeps back go to the DEBUG log under it, as before. */
        const val DEBUG_TAG = "CV:VoipDetect"

        /** C1: a candidate that forms this soon after the last one ended, with the same pair signature, is the same candidate for pacing. */
        const val FLAP_COALESCE_MS = 10_000L
    }

    private fun update(f: (VoipJudgeHistory.State) -> VoipJudgeHistory.State) { VoipJudgeHistory.state = f(VoipJudgeHistory.state) }

    /**
     * Writes [line] when its key is admitted (I8): the 1st, 2nd, 4th, 8th ... time within this candidate, and under the daily cap. A line
     * kept back is counted, and the count is said with the next one written.
     */
    private fun say(key: Line, line: () -> SafeLine) {
        val n = (lineCounts[key] ?: 0) + 1
        lineCounts = lineCounts + (key to n)
        if (n and (n - 1) != 0) { update { VoipJudgeHistory.notSaid(it) }; return }
        val (next, ok, unsaid) = VoipJudgeHistory.admitDaily(VoipJudgeHistory.state, nowMs())
        VoipJudgeHistory.state = next
        if (ok) record(VoipOwnersReader.withUnsaid(line(), unsaid))
    }

    /**
     * A judge line that already has its own per-candidate gate (the owners line, the source line, a retry, a busy lookup, a missing host): only
     * the daily cap applies (I8), so a pair that re-forms every few seconds cannot fill the always-on journal with one line per candidate.
     */
    fun sayDaily(line: SafeLine) {
        val (next, ok, unsaid) = VoipJudgeHistory.admitDaily(VoipJudgeHistory.state, nowMs())
        VoipJudgeHistory.state = next
        if (ok) record(VoipOwnersReader.withUnsaid(line, unsaid))
    }

    /** A judge's owners line: written when it changes within the candidate, then "still checking" at doubling gaps, under the daily cap. */
    fun sayOwners(line: SafeLine) {
        val admitted = ownersGate.admit(line)
        if (admitted != null) sayDaily(admitted) else com.baba.callvault.utils.AppLogger.d(DEBUG_TAG, line.render())
    }

    /** The "recorder host not connected" line, once per candidate, under the daily cap. */
    fun sayHostMissingOnce(line: SafeLine) {
        if (hostMissingSaid) return
        hostMissingSaid = true
        sayDaily(line)
    }

    /** The app's lists were read. */
    fun observe(sig: Sig) {
        val before = VoipJudgeHistory.state.sigSeq
        update { VoipJudgeHistory.observe(it, sig) }
        if (sig.pullWorthy) pairSig = sig.value
        if (VoipJudgeHistory.state.sigSeq == before) return
        if (sig.unparsed > 0) say(Line.UNPARSED) { VoipOwnersReader.unparsedLine(sig.unparsed) }
        if (sig.unknownWords.isEmpty()) return
        val (next, fresh) = VoipJudgeHistory.newUnknownWords(VoipJudgeHistory.state, sig.unknownWords)
        VoipJudgeHistory.state = next
        for (word in fresh) say(Line.UNKNOWN_STATE) { VoipOwnersReader.unknownStateLine(word.length) }
    }

    private fun refundIfReserved() {
        if (!reserved) return
        reserved = false
        update { VoipJudgeHistory.refund(it, nowMs()) }
    }

    /**
     * A candidate formed: its first judge runs after the hold, and nothing else is read to place it (I1). When it is a flap of the candidate
     * that just ended (C1: the same pair signature, within [FLAP_COALESCE_MS], its first judge had run) it is that candidate again: its tries,
     * its timer, its free dump, its memo use and its line gate carry on, and it gets no new start bound. Returns the detector's try count to
     * carry on with, or null for a new candidate.
     */
    fun candidateFormed(): Int? {
        refundIfReserved()
        update { VoipJudgeHistory.candidateFormed(it, nowMs()) }
        val flap = parked?.takeIf { it.sig == VoipJudgeHistory.state.sig.value && nowMs() - it.endedAtMs <= FLAP_COALESCE_MS }
        parked = null
        if (flap != null) { resume(flap); return flap.detectorTries }
        final = false
        firstDone = false
        lookupsStarted = 0
        memoUsed = false
        freeDumpUnused = true
        gapResets = 0
        lineCounts = emptyMap()
        ownersGate = VoipNormalModePolicy.JudgeLogGate()
        hostMissingSaid = false
        signalPending = false
        hostBackPending = false
        clock.reset()
        clock.schedule(VoipNormalModePolicy.HOLD_MS)
        return null
    }

    /**
     * C1: the flap's candidate carries on. A judge that was posted runs when it was due (at once if that has passed); one that was not posted
     * (its lookup was out, or it waited for one) runs after [VoipNormalModePolicy.JUDGE_RETRY_MS]; a final one stays final (the audio is the
     * same, so nothing re-opens it).
     */
    private fun resume(p: Parked) {
        final = p.final
        firstDone = true
        lookupsStarted = p.lookupsStarted
        memoUsed = p.memoUsed
        freeDumpUnused = p.freeDumpUnused
        gapResets = p.gapResets
        lineCounts = p.lineCounts
        ownersGate = p.ownersGate
        hostMissingSaid = p.hostMissingSaid
        signalPending = false
        hostBackPending = false
        clock.reset()
        if (p.final) return
        clock.schedule(p.dueAtMs?.let { maxOf(0L, it - nowMs()) } ?: VoipNormalModePolicy.JUDGE_RETRY_MS)
    }

    /**
     * The candidate ended ([wasLive]: there was one; [detectorTries]: its try count). Its posted judge goes with it, and an unspent token goes
     * back. A candidate whose first judge ran is parked for [FLAP_COALESCE_MS] (C1).
     */
    fun candidateEnded(wasLive: Boolean, detectorTries: Int = 0) {
        refundIfReserved()
        val sig = pairSig
        // A clear with no candidate (a callback in the flap's gap) leaves the parked one alone.
        if (wasLive) parked = if (firstDone && sig != null) Parked(
            nowMs(), sig, final, clock.dueAtOrNull(), detectorTries, lookupsStarted, freeDumpUnused, memoUsed, gapResets, lineCounts, ownersGate,
            hostMissingSaid,
        ) else null
        if (wasLive) update { VoipJudgeHistory.candidateEnded(it, nowMs()) }
        final = false
        signalPending = false
        hostBackPending = false
        clock.reset()
    }

    /** The posted confirm ran: a reserved token is spent, and this candidate's first judge has started. */
    fun confirmRan() {
        signalPending = false
        reserved = false
        firstDone = true
    }

    /** I1b: the memo's audio-only answer for the current audio, for this candidate's first judge only; null when it has none. */
    fun firstJudgeMemo(): VoipNormalModePolicy.Verdict? {
        if (lookupsStarted > 0 || memoUsed) return null
        val s = VoipJudgeHistory.state
        val name = VoipJudgeHistory.memoAnswer(s, s.sig.value, nowMs()) ?: return null
        // Only an audio-only verdict may stand in for a judge (I5): any other word read back from the memo is ignored and the judge runs.
        val verdict = VoipNormalModePolicy.Verdict.values().firstOrNull { it.name == name }?.takeIf { it in VoipNormalModePolicy.AUDIO_ONLY_VERDICTS }
        if (verdict != null) memoUsed = true
        return verdict
    }

    /** A memo answer that leaves the pair waiting: the next judge is the slow timer's, a real read, not sooner than its gap. */
    fun memoWait() {
        val now = nowMs()
        clock.schedule(maxOf(VoipNormalModePolicy.JUDGE_SLOW_RETRY_MS, VoipJudgeHistory.state.nextTimerAtMs - now))
    }

    /** How the lookup about to start may read its dump (pure: nothing is spent until [lookupStarted]). */
    fun beforeLookup(): LookupPlan {
        val permit = VoipJudgeHistory.dumpPermit(VoipJudgeHistory.state, nowMs(), firstJudgeFree = lookupsStarted == 0 && freeDumpUnused)
        return when (permit) {
            DumpPermit.NOW -> LookupPlan(dumpAllowed = true, free = false, deferAtMs = null, capFull = false)
            DumpPermit.FREE -> LookupPlan(dumpAllowed = true, free = true, deferAtMs = null, capFull = false)
            is DumpPermit.DEFER -> LookupPlan(dumpAllowed = false, free = false, deferAtMs = permit.atMs, capFull = permit.capFull)
        }
    }

    /**
     * A lookup of [sigValue] starts (after the host and busy checks, I4a): it is a try and sets the tried signature. The candidate's first
     * lookup takes a token if one is there, without waiting (I1), and is the only one that may use the free dump (I3).
     */
    fun lookupStarted(sigValue: String) {
        if (lookupsStarted == 0) update { VoipJudgeHistory.firstJudgeToken(it, nowMs()) }
        lookupsStarted++
        update { VoipJudgeHistory.judgeStarted(it, sigValue) }
    }

    /** The judge started on time and its dump waits for the floor ([plan]'s time): the same judge's dump runs then. Said, gated. */
    fun dumpDeferred(plan: LookupPlan) {
        val wait = maxOf(0L, (plan.deferAtMs ?: nowMs()) - nowMs())
        clock.schedule(wait)
        if (plan.capFull) say(Line.FREE_DUMP_CAP) { VoipOwnersReader.freeDumpCapLine(wait) }
        else say(Line.DUMP_FLOOR) { VoipOwnersReader.dumpFloorLine(wait) }
    }

    /** A lookup ended; [plan] was its plan and [outcome] how its dump went. A free dump that ran is counted against the hour (I3). */
    fun lookupEnded(plan: LookupPlan, outcome: VoipOwnersReader.DumpOutcome?, slot: String?) {
        freeDumpUnused = false
        noteDump(outcome, slot)
        val ran = outcome == VoipOwnersReader.DumpOutcome.ANSWERED || outcome == VoipOwnersReader.DumpOutcome.NO_ANSWER ||
            outcome == VoipOwnersReader.DumpOutcome.TIMED_OUT
        if (plan.free && ran) update { VoipJudgeHistory.freeDumpSpent(it, nowMs()) }
    }

    /** The candidate's last judge was final. */
    fun markFinal() { final = true }

    fun tag(): Tag = VoipJudgeHistory.state.let { Tag(clock.generation, it.sigSeq, it.sig.value) }

    /** A lookup's answer is not for this candidate any more: a dump that ran still counts against the floor; it arms nothing (L9). */
    fun staleDrop(kind: LookupKind, tries: Int) {
        update { VoipJudgeHistory.judgeEnded(it, kind, nowMs(), null) }
        say(Line.STALE_DROP) { VoipOwnersReader.staleDropLine(tries) }
    }

    /** How the dump went on binder [slot]: a dump that did not answer in time, or found its slot taken, marks that binder hung (I9). */
    private fun noteDump(outcome: VoipOwnersReader.DumpOutcome?, slot: String?) {
        if (outcome != VoipOwnersReader.DumpOutcome.TIMED_OUT && outcome != VoipOwnersReader.DumpOutcome.BUSY) return
        update { VoipJudgeHistory.dumpHung(it, slot) }
        say(Line.HOST_HUNG) { VoipOwnersReader.hostHungLine() }
    }

    /** The host could not read Telecom's gate, so it read the full dump (D1): said, gated per candidate. */
    fun noteTelGateUnread(tries: Int) = say(Line.TEL_GATE_UNREAD) { VoipOwnersReader.telGateUnreadLine(tries) }

    /** The judge read [tag]'s audio and said [verdict]: remembered (audio-only verdicts only) when the audio is still what it was when the read began. */
    fun memoIfStable(tag: Tag, verdict: VoipNormalModePolicy.Verdict, sigNow: Sig, tries: Int) {
        update { VoipJudgeHistory.observe(it, sigNow) }
        if (VoipJudgeHistory.state.sigSeq == tag.seq) update { VoipJudgeHistory.memoPut(it, tag.sig, verdict, nowMs()) }
        else say(Line.UNSTABLE) { VoipOwnersReader.unstableLine(tries) }
    }

    /** A failed read of [sigValue]: true when this is its one retry (I4b; it takes a token if one is there). */
    fun takeRetry(sigValue: String): Boolean {
        val (next, ok) = VoipJudgeHistory.takeRetry(VoipJudgeHistory.state, sigValue, nowMs())
        VoipJudgeHistory.state = next
        return ok
    }

    /** A judge ended without a pacer wait (a fast-phase judge, a final one, a start). */
    fun judged(kind: LookupKind) = update { VoipJudgeHistory.judgeEnded(it, kind, nowMs(), null) }

    /** A slow judge ended: the next one is posted after this kind's gap. [why]: the last word of the judge for the "still checking" line. */
    fun slowJudged(kind: LookupKind, answerKey: String?, why: SafeLine) {
        val (next, delay, usedReset) = VoipJudgeHistory.afterSlowJudge(VoipJudgeHistory.state, kind, answerKey, nowMs(), gapResets)
        VoipJudgeHistory.state = next
        if (usedReset) gapResets++
        clock.schedule(delay)
        if (VoipNormalModePolicy.logSlowCheck(next.tries)) record(VoipOwnersReader.slowLine(next.tries, why, kind, delay))
    }

    /** A callback came; the signature was already observed. True when it re-opened a final candidate (the caller clears its judged flag). */
    fun signalPull(v: View): Boolean {
        if (!v.live || v.callActive || signalPending || v.lookupBusy || v.judgeWaiting || !firstDone) return false
        val s = VoipJudgeHistory.state
        if (!final && (s.tries < VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES || v.judged)) return false   // the fast phase paces itself
        val now = nowMs()
        val plan = VoipJudgeHistory.planSignal(s, now) ?: return false
        val reopened = final
        if (reopened) say(Line.REOPEN_FINAL) { VoipOwnersReader.reopenFinalLine() }
        final = false
        planned(plan, now)
        if (clock.scheduleIfEarlier(maxOf(0L, plan.atMs - now))) {
            say(Line.PULLED_SIGNAL) { VoipOwnersReader.pulledLine(PullReason.SIGNAL, now - (s.lastJudgeAtMs ?: v.sinceMs)) }
        } else {
            refundIfReserved()   // I2: an earlier judge is already posted, so this token is not spent
            signalPending = false
        }
        return reopened
    }

    /** A pull was planned: its token is reserved, and a deferral is said. */
    private fun planned(plan: VoipJudgeHistory.SignalPlan, now: Long) {
        VoipJudgeHistory.state = plan.state
        reserved = true
        signalPending = true
        val wait = maxOf(0L, plan.atMs - now)
        if (plan.budgetDeferred) say(Line.BUDGET_SPENT) { VoipOwnersReader.budgetSpentLine(wait) }
        if (plan.floorDeferred) say(Line.DUMP_FLOOR) { VoipOwnersReader.dumpFloorLine(wait) }
    }

    /** The binder now connected: its dump slot, and whether a dump on that very slot still hangs (I9). */
    private fun currentSlot(): Pair<String?, Boolean> {
        val slot = com.baba.callvault.server.RecorderConnection.service?.let { VoipOwnersReader.slotOf(it) }
        return slot to (slot != null && com.baba.callvault.integrations.adb.BoundedCall.isRunning(com.baba.callvault.integrations.adb.BoundedName.JUDGE_DUMP, slot))
    }

    /** A fresh recorder binder is here (the detector's hook). */
    fun hostBackNow(v: View) { val (slot, hung) = currentSlot(); hostBackPull(v, slot, hung) }

    /** A fresh recorder binder ([slot]: its dump slot; [slotHung]: an earlier dump on that very slot still runs). */
    fun hostBackPull(v: View, slot: String?, slotHung: Boolean) {
        if (!v.live || v.callActive || final) { update { VoipJudgeHistory.hostBackIdle(it, slot, slotHung) }; return }
        if (v.lookupBusy) { hostBackPending = true; return }
        val s = VoipJudgeHistory.state
        val now = nowMs()
        val plan = VoipJudgeHistory.planHostBack(s, now, slot, slotHung)
        VoipJudgeHistory.state = plan.state
        if (plan.pendingUnread) { signalPending = true; reserved = true }
        if (clock.scheduleIfEarlier(maxOf(0L, plan.atMs - now))) {
            say(Line.PULLED_HOST_BACK) { VoipOwnersReader.pulledLine(PullReason.HOST_BACK, now - (s.lastJudgeAtMs ?: v.sinceMs)) }
        } else if (plan.pendingUnread) {
            refundIfReserved()
            signalPending = false
        }
    }

    /** A lookup ended and its answer was judged: a pull that arrived meanwhile, and a signature that moved meanwhile, are looked at now. */
    fun afterLookup(v: View, rejudgeScheduled: Boolean): Boolean {
        if (hostBackPending) { hostBackPending = false; hostBackNow(v) }
        return !rejudgeScheduled && signalPull(v)
    }
}
