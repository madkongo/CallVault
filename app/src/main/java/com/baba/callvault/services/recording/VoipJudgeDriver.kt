/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.SystemClock
import com.baba.callvault.services.recording.VoipJudgeHistory.Line
import com.baba.callvault.services.recording.VoipJudgeSignal.Sig
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipNormalModePolicy.PullReason
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine

/**
 * The normal-mode judge's drive (BabApps #579 round 3): when the next judge runs, what pulls it forward, and what is remembered between
 * judges. One per detector, main thread only. [VoipCallDetector] keeps the candidate (its audio, its tap, its lookup thread) and asks
 * this for every decision about time; the process-wide memory is [VoipJudgeHistory].
 *
 * A callback pulls only when the call-voice audio the app sees holds something no read has answered yet, and only with a token. A repeat
 * of an answered signature never pulls: its audio inputs are the same, and what they do not cover (Telecom, the user's mark, the carrier,
 * the host) is the slow timer's and the host-back pull's.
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

    /** The candidate's last judge was final: only new call audio re-opens it. */
    var final = false
        private set

    /** A pulled judge is posted (or the timer is due sooner): it reads the latest audio, so a second pull would only spend a token. */
    private var signalPending = false
    private var hostBackPending = false

    private fun nowMs() = SystemClock.elapsedRealtime()

    private fun admit(line: Line): Boolean {
        val (next, ok) = VoipJudgeHistory.admitLine(VoipJudgeHistory.state, line)
        VoipJudgeHistory.state = next
        return ok
    }

    private fun update(f: (VoipJudgeHistory.State) -> VoipJudgeHistory.State) { VoipJudgeHistory.state = f(VoipJudgeHistory.state) }

    /** The app's lists were read. */
    fun observe(sig: Sig) {
        val before = VoipJudgeHistory.state.sigSeq
        update { VoipJudgeHistory.observe(it, sig) }
        if (VoipJudgeHistory.state.sigSeq != before && sig.unparsed > 0 && admit(Line.UNPARSED)) record(VoipOwnersReader.unparsedLine(sig.unparsed))
    }

    /** A candidate formed: its first judge runs after the hold, and after the pacer's wait and a token when this history has used its fast tries. */
    fun candidateFormed() {
        val now = nowMs()
        update { VoipJudgeHistory.candidateFormed(it, now) }
        final = false
        signalPending = false
        hostBackPending = false
        clock.reset()
        val s = VoipJudgeHistory.state
        var delay = VoipNormalModePolicy.HOLD_MS
        if (s.tries >= VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES) {
            val plan = VoipJudgeHistory.planSignal(s, now)
            val at = if (plan == null) s.nextTimerAtMs else { planned(plan, now); plan.atMs }
            delay = maxOf(delay, at - now)
        }
        clock.schedule(delay)
    }

    /** The candidate ended ([wasLive]: there was one). Its posted judge goes with it. */
    fun candidateEnded(wasLive: Boolean) {
        if (wasLive) update { VoipJudgeHistory.candidateEnded(it, nowMs()) }
        final = false
        signalPending = false
        hostBackPending = false
        clock.reset()
    }

    fun confirmRan() { signalPending = false }

    fun judgeStarted() = update { VoipJudgeHistory.judgeStarted(it) }

    /** The candidate's last judge was final. */
    fun markFinal() { final = true }

    fun tag(): Tag = VoipJudgeHistory.state.let { Tag(clock.generation, it.sigSeq, it.sig.value) }

    /** A lookup's answer is not for this candidate any more: the dump that ran still counts against the floor. */
    fun staleDrop(kind: LookupKind, tries: Int) {
        update { VoipJudgeHistory.judgeEnded(it, kind, nowMs(), null) }
        if (admit(Line.STALE_DROP)) record(VoipOwnersReader.staleDropLine(tries))
    }

    /** The recorder host did not answer the dump (cap passed, or an earlier one still runs). */
    fun noteDump(outcome: VoipOwnersReader.DumpOutcome?) {
        if ((outcome == VoipOwnersReader.DumpOutcome.TIMED_OUT || outcome == VoipOwnersReader.DumpOutcome.BUSY) && admit(Line.HOST_HUNG)) record(VoipOwnersReader.hostHungLine())
    }

    /** The judge read [tag]'s audio and said [answer]: remembered only when the audio is still what it was when the read began. */
    fun memoIfStable(tag: Tag, answer: String, sigNow: Sig, tries: Int) {
        update { VoipJudgeHistory.observe(it, sigNow) }
        if (VoipJudgeHistory.state.sigSeq == tag.seq) update { VoipJudgeHistory.memoPut(it, tag.sig, answer) }
        else if (admit(Line.UNSTABLE)) record(VoipOwnersReader.unstableLine(tries))
    }

    /** A judge ended without a pacer wait (a fast-phase judge, a final one, a start). */
    fun judged(kind: LookupKind) = update { VoipJudgeHistory.judgeEnded(it, kind, nowMs(), null) }

    /** A slow judge ended: the next one is posted after this kind's gap. [why]: the last word of the judge for the "still checking" line. */
    fun slowJudged(kind: LookupKind, answerKey: String?, why: Arg) {
        val (next, delay) = VoipJudgeHistory.afterSlowJudge(VoipJudgeHistory.state, kind, answerKey, nowMs())
        VoipJudgeHistory.state = next
        clock.schedule(delay)
        if (VoipNormalModePolicy.logSlowCheck(next.tries)) record(VoipOwnersReader.slowLine(next.tries, why, kind, delay))
    }

    /** A callback came; the signature was already observed. True when it re-opened a final candidate (the caller clears its judged flag). */
    fun signalPull(v: View): Boolean {
        if (!v.live || v.callActive || signalPending || v.lookupBusy || v.judgeWaiting) return false
        val s = VoipJudgeHistory.state
        if (!final && (s.tries < VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES || v.judged)) return false   // the fast phase paces itself
        val now = nowMs()
        val plan = VoipJudgeHistory.planSignal(s, now) ?: return false
        val reopened = final
        if (reopened && admit(Line.REOPEN_FINAL)) record(VoipOwnersReader.reopenFinalLine())
        final = false
        planned(plan, now)
        if (clock.scheduleIfEarlier(maxOf(0L, plan.atMs - now)) && admit(Line.PULLED_SIGNAL)) {
            record(VoipOwnersReader.pulledLine(PullReason.SIGNAL, now - (s.lastJudgeAtMs ?: v.sinceMs)))
        }
        return reopened
    }

    /** A pull was planned: its token is spent, and a deferral is said. */
    private fun planned(plan: VoipJudgeHistory.SignalPlan, now: Long) {
        VoipJudgeHistory.state = plan.state
        signalPending = true
        val wait = maxOf(0L, plan.atMs - now)
        if (plan.budgetDeferred && admit(Line.BUDGET_SPENT)) record(VoipOwnersReader.budgetSpentLine(wait))
        if (plan.floorDeferred && admit(Line.DUMP_FLOOR)) record(VoipOwnersReader.dumpFloorLine(wait))
    }

    /** A fresh recorder binder. */
    fun hostBackPull(v: View) {
        if (!v.live || v.callActive) { update { VoipJudgeHistory.hostBackIdle(it) }; return }
        if (v.lookupBusy) { hostBackPending = true; return }
        val s = VoipJudgeHistory.state
        if (final || s.tries < VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES) { update { VoipJudgeHistory.hostBackIdle(it) }; return }
        val now = nowMs()
        val plan = VoipJudgeHistory.planHostBack(s, now)
        VoipJudgeHistory.state = plan.state
        if (plan.pendingUnread) signalPending = true
        if (clock.scheduleIfEarlier(maxOf(0L, plan.atMs - now)) && admit(Line.PULLED_HOST_BACK)) {
            record(VoipOwnersReader.pulledLine(PullReason.HOST_BACK, now - (s.lastJudgeAtMs ?: v.sinceMs)))
        }
    }

    /** A lookup ended and its answer was judged: a pull that arrived meanwhile, and a signature that moved meanwhile, are looked at now. */
    fun afterLookup(v: View, rejudgeScheduled: Boolean): Boolean {
        if (hostBackPending) { hostBackPending = false; hostBackPull(v) }
        return !rejudgeScheduled && signalPull(v)
    }
}
