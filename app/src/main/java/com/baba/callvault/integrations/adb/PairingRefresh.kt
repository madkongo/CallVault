/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Verdict
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

/** Which words the "can't refresh its pairing" notice uses (round 4, L2): only [EXACT] names a date Android itself reported. */
internal enum class NoticeKind { EXACT, MAY_UNCONFIRMED, MAY_NOT_REFRESHED }

/** What the refresh reads and does around the hop, besides the hop's own steps (the phone's implementation reads real settings; a test brings fakes). */
internal interface RefreshEnv {
    fun inputs(trigger: Trigger, read: PairingRead?): PairingRefreshPolicy.Inputs
    fun closeInputs(): PairingClosePass.Inputs

    /** Our own pairing time over a connection that is open now (no connect); unreadable when there is none. */
    fun readTruth(): PairingRead
    fun nowWall(): Long

    /** The limit the clock is judged against (the setting, or seven days when it cannot be trusted). */
    fun effectiveLimitMs(): Long
    fun rearmAt(wall: Long)
    fun cancelAlarm()

    /** Says [line] once per change of [key] (a repeated verdict is one line). */
    fun say(key: String, line: SafeLine)

    /**
     * The "CallVault can't refresh its pairing; Android forgets it around <date>" notice (posted at most once per cycle by the caller). [exact] false:
     * the date comes from our own stamp, so the words say "may" (round 3, H1).
     */
    fun postNotice(deadlineWall: Long, kind: NoticeKind = NoticeKind.EXACT) {}

    /** The same notice when no pairing time is known at all (round 4, M2): no date, "may". */
    fun postUndatedNotice() {}

    /** The refresh worked: any such notice goes. */
    fun clearNotice() {}
}

/** When the wake-up alarm next fires (design E2 §1.4): at the due time, an hour after a verdict that may clear, never after a terminal one. */
internal object PairingAlarmPlan {
    const val RETRY_MS = PairingRefreshPolicy.HOUR_MS

    /** With no pairing time and no network that can carry the listener, the alarm gives up after this many skips in a row (1 + 2 + 4 + 8 h of waiting). */
    const val NO_CLOCK_MAX_NET_SKIPS = 4

    /**
     * Round 4: the one Doze-safe check a day for a close that cannot be tried now (adbd is down, or the mode is not ours). Nothing is switched on for it:
     * it only asks whether adbd has come up, which the keep-alive's own triggers usually say sooner.
     */
    const val DAILY_CHECK_MS = 24 * PairingRefreshPolicy.HOUR_MS

    /** The refresh starts a day before Android forgets the key. */
    fun dueAt(lastWall: Long, limitMs: Long): Long = lastWall + limitMs - PairingRefreshPolicy.NOTICE_LEAD_MS

    /** The last moment worth waking the phone for, this long before the deadline (a hop needs minutes; [PairingRefreshPolicy.TOO_CLOSE_MS] is the hard stop). */
    const val LAST_CHANCE_MARGIN_MS = 30 * 60_000L

    fun lastChanceAt(lastWall: Long?, limitMs: Long): Long? = lastWall?.let { it + limitMs - LAST_CHANCE_MARGIN_MS }

    /**
     * [netSkips]: skips in a row because the network could not carry the listener. The wait doubles with each (1, 2, 4, then 8 h), so a day that
     * can never succeed wakes the phone about 6 times instead of 24 (round 3, M1), and never later than [lastChanceAt].
     */
    fun after(verdict: Verdict, dueAt: Long?, nowWall: Long, netSkips: Int = 0, lastChanceAt: Long? = null): Long? = when (verdict) {
        Verdict.NOT_DUE -> dueAt
        // Round 5 (M2): every refusal the user or the phone may clear backs off the same way (1, 2, 4, 8 h), capped by the last chance, and with no pairing
        // time at all stops after a few. A call ends by itself, so it keeps the hour.
        Verdict.NETWORK, Verdict.GATE, Verdict.BLOCKED, Verdict.NOT_OUR_ON, Verdict.HIDDEN -> networkRetry(nowWall, netSkips, lastChanceAt)
        Verdict.CALL, Verdict.BACKING_OFF -> nowWall + RETRY_MS
        else -> null
    }

    private fun networkRetry(nowWall: Long, netSkips: Int, lastChanceAt: Long?): Long? {
        val at = nowWall + PairingRefreshPolicy.backoffMs(netSkips)
        if (lastChanceAt == null) return if (netSkips >= NO_CLOCK_MAX_NET_SKIPS) null else at
        return if (lastChanceAt <= nowWall) null else minOf(at, lastChanceAt)
    }

    /**
     * The close pass's alarm (round 4). A call or a back-off is retried in five minutes (bounded by the quick tries). Every other reason a close cannot
     * run now (stood down, adbd down, the mode not ours, a network or gate that only a Wireless-debugging switch-on would need) means nothing can be
     * listening yet or the user's own triggers will ask: ONE Doze-safe check a day, never an hourly wake-up.
     */
    fun afterClose(verdict: PairingClosePass.Verdict, nowWall: Long): Long? = when (verdict) {
        PairingClosePass.Verdict.CALL, PairingClosePass.Verdict.BACKING_OFF -> nowWall + PairingClosePass.RETRY_ALARM_MS
        PairingClosePass.Verdict.STOOD_DOWN, PairingClosePass.Verdict.ADBD_DOWN, PairingClosePass.Verdict.NOT_THIS_MODE,
        PairingClosePass.Verdict.NETWORK, PairingClosePass.Verdict.GATE, PairingClosePass.Verdict.BLOCKED, PairingClosePass.Verdict.NOT_OUR_ON,
        -> nowWall + DAILY_CHECK_MS
        else -> null
    }
}

/**
 * One pass of the pairing refresh (BabApps #496, design E2 §1.3, §1.4 and round 3 M2): first a listener a hop left open is closed (C+), then
 * the rules decide, then the hop runs, then the alarm is set for what follows. Every verdict is one typed line, said once per change.
 */
internal object PairingRefresh {
    /** An alarm for "judge it now": a clock that is absent is due, and the first read of the true time decides. */
    const val SOON_MS = 60_000L

    /** The skip count stops growing here (the wait is capped at 8 h by then). */
    private const val MAX_NET_SKIPS = PairingAlarmPlan.NO_CLOCK_MAX_NET_SKIPS

    /** The skips an alarm run counts in a row ([PairingClock.netSkips]): the refusals that may clear by themselves. */
    private val BACKOFF_VERDICTS = setOf(Verdict.NETWORK, Verdict.GATE, Verdict.BLOCKED, Verdict.NOT_OUR_ON, Verdict.HIDDEN)

    /** A worker pass or a join: a leftover listener is closed (never a new one opened), and nothing else. */
    suspend fun closeOnly(env: RefreshEnv, steps: HopSteps, clock: PairingClock) {
        if (clock.marker().stage != HopStage.ARM_SENT) return
        if (!replanIfCancelled(env, clock) { closeLeftover(Trigger.ALARM, env, steps, clock) }) planAfterClose(env, clock)
    }

    /**
     * The close pass found the probe gate taken by another pass (G04-E2 r5): the marker is still set, and a bare return would leave no alarm that
     * closes it. A retry in five minutes, unless an alarm that is already due sooner stands.
     */
    fun replanAfterBusyGate(env: RefreshEnv, clock: PairingClock) {
        if (clock.marker().stage != HopStage.ARM_SENT) return
        val now = env.nowWall()
        val at = now + PairingClosePass.RETRY_ALARM_MS
        if (clock.plannedAt() in (now + 1)..at) return
        env.say("close-gate-busy", SafeLine.of(WdLines.PR_SKIP, Arg.code(PairingRefreshPolicy.Verdict.GATE)))
        replan(env, at)
    }

    /**
     * A pass cancelled in the middle (the worker was stopped) never reaches the plan at its end: the retry is planned here, then the cancellation goes on
     * (G04-E2 r5). With the marker set the close retry is soon; otherwise the ordinary retry.
     */
    private inline fun <T> replanIfCancelled(env: RefreshEnv, clock: PairingClock, block: () -> T): T = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        // The whole planning is guarded: a throw from the clock or the alarm must neither replace the cancellation nor go unsaid.
        try {
            val now = env.nowWall()
            val soon = if (clock.marker().stage == HopStage.ARM_SENT) PairingClosePass.RETRY_ALARM_MS else PairingAlarmPlan.RETRY_MS
            if (clock.plannedAt() !in (now + 1)..(now + soon)) replan(env, now + soon)
        } catch (t: Exception) {
            runCatching { env.say("replan-failed", SafeLine.of(WdLines.PR_REPLAN_FAILED, Arg.cls(t))) }
        }
        throw e
    }

    /**
     * Plans the alarm from what is known without a connection: our stamp (or "due now" when there is none), the rules, and the pending alarm
     * left alone so a busy phone's passes cannot keep pushing it out.
     */
    fun plan(env: RefreshEnv, clock: PairingClock, force: Boolean = false) {
        val now = env.nowWall()
        val d = PairingRefreshPolicy.decide(env.inputs(Trigger.ALARM, null))
        val last = clock.lastKeyAuthWall()
        val due = last?.let { PairingAlarmPlan.dueAt(it, env.effectiveLimitMs()) }
        // A clock that is absent (an upgrade, a phone whose time can never be read) is DUE: the first hop is planned in an hour, not in a minute (an
        // update's or a boot's other work goes first), and its connect starts a clock of ours (round 3, H1).
        val at = when {
            d.verdict == Verdict.RUN && last == null -> now + PairingRefreshPolicy.HOUR_MS
            d.verdict == Verdict.RUN -> now + SOON_MS
            d.verdict == Verdict.BACKING_OFF -> backingOffUntil(env, clock, now)
            else -> PairingAlarmPlan.after(d.verdict, due, now, clock.netSkips(), PairingAlarmPlan.lastChanceAt(last, env.effectiveLimitMs()))
        }
        tell(env, clock, d.verdict, false, last, d.limitAssumed, readFound = false, attempted = false)
        if (at == null) {
            if (force || clock.plannedAt() != 0L) { clock.setPlannedAt(0L); env.cancelAlarm() }
            return
        }
        if (!force && clock.plannedAt() > now) return
        clock.setPlannedAt(at)
        env.rearmAt(at)
    }

    /** The earliest the back-off lets another try start (never sooner than five minutes from now: a wake-up for nothing is not worth it). */
    private fun backingOffUntil(env: RefreshEnv, clock: PairingClock, now: Long): Long =
        maxOf(now + PairingClosePass.RETRY_ALARM_MS, clock.lastTryWall() + PairingRefreshPolicy.backoffMs(clock.failedHops()))

    suspend fun run(trigger: Trigger, env: RefreshEnv, steps: HopSteps, clock: PairingClock) {
        if (clock.marker().stage == HopStage.ARM_SENT && !replanIfCancelled(env, clock) { closeLeftover(trigger, env, steps, clock) }) {
            // Never a new listener while one may still be open; whatever the close pass left, the alarm is planned from it.
            planAfterClose(env, clock)
            return
        }
        val read = env.readTruth()
        // The read taken here is the truth, whatever the rest of this pass decides: it is saved (T1, round 2 H1).
        PairingHop.commitRead(read, clock)
        val decision = PairingRefreshPolicy.decide(env.inputs(trigger, read))
        if (decision.verdict != Verdict.RUN) {
            env.say("skip-${decision.verdict}", SafeLine.of(WdLines.PR_SKIP, Arg.code(decision.verdict)))
            val last = (read as? PairingRead.Found)?.lastConnectionMs ?: clock.lastKeyAuthWall()
            tell(env, clock, decision.verdict, false, last, decision.limitAssumed, read is PairingRead.Found)
            val due = last?.let { PairingAlarmPlan.dueAt(it, env.effectiveLimitMs()) }
            if (decision.verdict in BACKOFF_VERDICTS) countNetSkip(trigger, clock)
            replan(env, nextAfterSkip(env, clock, decision.verdict, due, last))
            return
        }
        val via = if (trigger == Trigger.ALARM) PairingHop.Via.ALARM else PairingHop.Via.CALL_END
        val outcome = replanIfCancelled(env, clock) { PairingHop.run(via, read, steps, clock) { fresh -> PairingRefreshPolicy.clockVerdict(env.inputs(trigger, fresh)) } }
        val newLast = clock.lastKeyAuthWall()
        when (outcome) {
            is PairingHop.Outcome.Done -> {
                clock.setFailedHops(0)
                clock.setNetSkips(0)
                env.clearNotice()
            }
            is PairingHop.Outcome.Skipped -> {
                val due = newLast?.let { PairingAlarmPlan.dueAt(it, env.effectiveLimitMs()) }
                if (outcome.verdict in BACKOFF_VERDICTS) countNetSkip(trigger, clock)
                tell(env, clock, outcome.verdict, false, newLast, decision.limitAssumed, readFound = newLast != null && clock.source() == ClockSource.READ)
                replan(env, nextAfterSkip(env, clock, outcome.verdict, due, newLast))
                return
            }
            else -> {
                val failed = outcome is PairingHop.Outcome.Failed || outcome is PairingHop.Outcome.Ineffective
                if (outcome is PairingHop.Outcome.Failed) clock.setFailedHops(clock.failedHops() + 1)
                tell(env, clock, Verdict.RUN, failed, (read as? PairingRead.Found)?.lastConnectionMs ?: newLast, decision.limitAssumed, read is PairingRead.Found)
            }
        }
        val planned = when {
                outcome is PairingHop.Outcome.Done && newLast != null -> PairingAlarmPlan.dueAt(newLast, env.effectiveLimitMs())
                outcome is PairingHop.Outcome.Failed || outcome is PairingHop.Outcome.Ineffective ->
                    env.nowWall() + PairingRefreshPolicy.backoffMs(clock.failedHops())
                else -> env.nowWall() + PairingAlarmPlan.RETRY_MS
            }
        // Round 5 (security N3): a hop that ended with its listener still open (the close failed, the process died) plans the close retry, never the
        // refresh a week away: with the keep-alive dead this alarm is the only thing that closes it.
        replan(env, if (clock.marker().stage == HopStage.ARM_SENT) minOf(planned, env.nowWall() + PairingClosePass.RETRY_ALARM_MS) else planned)
    }

    private fun nextAfterSkip(env: RefreshEnv, clock: PairingClock, verdict: Verdict, due: Long?, last: Long?): Long? {
        if (verdict == Verdict.BACKING_OFF) return backingOffUntil(env, clock, env.nowWall())
        val at = PairingAlarmPlan.after(verdict, due, env.nowWall(), clock.netSkips(), PairingAlarmPlan.lastChanceAt(last, env.effectiveLimitMs()))
        // Round 4 (M2): with no pairing time at all the retries end here (told once, logged); a trusted network later plans a new one from the tick.
        if (at == null && last == null && verdict in BACKOFF_VERDICTS) env.say("no-clock-gave-up", SafeLine.of(WdLines.PR_NO_CLOCK_GAVE_UP))
        return at
    }

    /** Only an alarm run counts a network skip: a call that ends off Wi-Fi is not the alarm failing, and must not stretch its wait. */
    private fun countNetSkip(trigger: Trigger, clock: PairingClock) {
        if (trigger == Trigger.ALARM) clock.setNetSkips(minOf(clock.netSkips() + 1, MAX_NET_SKIPS))
    }

    /** True when the marker was only stale (another boot) and the pass goes on as an ordinary one. */
    private suspend fun closeLeftover(trigger: Trigger, env: RefreshEnv, steps: HopSteps, clock: PairingClock): Boolean {
        val decision = PairingClosePass.decide(env.closeInputs())
        when (decision.verdict) {
            PairingClosePass.Verdict.OFFLINE_RECORDING -> {
                // The user turned off-Wi-Fi recording on: the listener is theirs now, so it stays and the marker goes.
                clock.setMarker(HopMarker(HopStage.NONE, clock.marker().bootCount))
                PairingHop.clearStuckIfTold(steps, clock)
                env.say("marker-offline", SafeLine.of(WdLines.PR_MARKER_CLEARED_OFFLINE))
                return true
            }
            PairingClosePass.Verdict.CLEAR_MARKER -> {
                clock.setMarker(HopMarker(HopStage.NONE, clock.marker().bootCount))
                PairingHop.clearStuckIfTold(steps, clock)
                env.say("marker-cleared", SafeLine.of(WdLines.PR_MARKER_CLEARED_BOOT))
                return true
            }
            PairingClosePass.Verdict.RUN -> {
                // The residual of C+: a call that came before the next trusted join reopened the listener for that call; said, then closed.
                if (trigger == Trigger.CALL_END) env.say("residual", SafeLine.of(WdLines.PR_RESIDUAL))
                env.say("close-run", SafeLine.of(WdLines.PR_CLOSE_PASS, Arg.code(decision.verdict)))
                PairingClosePass.run(decision.needsWirelessDebugging, steps, clock)
            }
            else -> {
                if (decision.verdict == PairingClosePass.Verdict.ADBD_DOWN) env.say("close-adbd-down", SafeLine.of(WdLines.PR_CLOSE_ADBD_DOWN))
                else env.say("close-${decision.verdict}", SafeLine.of(WdLines.PR_CLOSE_PASS, Arg.code(decision.verdict)))
                // Round 4: a pass that has stood down tells the user whatever the counter says, once per marker.
                // Not for ADBD_DOWN (round 5): nothing listens while adbd is down, so "a port is open" would not be true; the failed close itself told.
                if (decision.verdict == PairingClosePass.Verdict.STOOD_DOWN) PairingHop.tellStuckOnce(steps, clock)
            }
        }
        return false
    }

    private fun planAfterClose(env: RefreshEnv, clock: PairingClock) {
        val marker = clock.marker()
        if (marker.stage == HopStage.ARM_SENT) {
            // Round 3, R1: a stood-down pass is not given up on: its alarm is the slow try, an hour after the last one.
            val verdict = PairingClosePass.decide(env.closeInputs()).verdict
            replan(env, PairingAlarmPlan.afterClose(verdict, env.nowWall()))
            return
        }
        replan(env, clock.lastKeyAuthWall()?.let { PairingAlarmPlan.dueAt(it, env.effectiveLimitMs()) })
    }

    /**
     * The warning layer (design E2 §1.8, coordinator round 1b): in the last day, for a cause the user can fix, once per cycle, and "Stay paired for
     * good" is offered once more through the Home question (the notice's tap lands there).
     */
    private fun tell(
        env: RefreshEnv, clock: PairingClock, verdict: Verdict, hopFailed: Boolean, last: Long?, limitAssumed: Boolean, readFound: Boolean,
        attempted: Boolean = true,
    ) {
        if (last == null) {
            // Round 4 (M2): no pairing time at all (paired before this build, nothing readable) and the refresh cannot run: one notice without a date. Only
            // after an attempt: a plan made at boot or on a tick has tried nothing yet.
            if (attempted && PairingNoticePolicy.decideUndated(verdict, hopFailed, clock.noticeFor(), limitAssumed)) {
                clock.setNoticeFor(PairingNoticePolicy.UNDATED_TOLD)
                clock.setOfferPending(true)
                env.say("notice-undated", SafeLine.of(WdLines.PR_NOTICE_UNDATED))
                env.postUndatedNotice()
            }
            return
        }
        val deadline = last + env.effectiveLimitMs()
        // The time is exact when it came from our own key's entry in dumpsys adb. On Android 12+ it never does, so a stamp of ours may carry the notice
        // too, worded as "may" (round 3, H1). A limit we could not read or prove still posts nothing (round 2, M5).
        val exact = readFound || clock.source() == ClockSource.READ
        val failing = hopFailed || clock.failedHops() >= PairingRefreshPolicy.FAILED_NOTICE_AFTER
        if (!PairingNoticePolicy.decide(verdict, failing, deadline - env.nowWall(), clock.noticeFor(), last, limitAssumed)) return
        clock.setNoticeFor(last)
        clock.setOfferPending(true)
        // Round 4 (L2): "could not be confirmed" only when a refresh really ran (our stamp is from a hop); otherwise none ran, and the words say so.
        val kind = when {
            exact -> NoticeKind.EXACT
            clock.source() == ClockSource.HOP_UNCONFIRMED -> NoticeKind.MAY_UNCONFIRMED
            else -> NoticeKind.MAY_NOT_REFRESHED
        }
        env.postNotice(deadline, kind)
    }

    private fun replan(env: RefreshEnv, at: Long?) {
        if (at == null) env.cancelAlarm() else env.rearmAt(at)
    }
}
