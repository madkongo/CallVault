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

    /** The "CallVault can't refresh its pairing; Android forgets it around <date>" notice (posted at most once per cycle by the caller). */
    fun postNotice(deadlineWall: Long) {}

    /** The refresh worked: any such notice goes. */
    fun clearNotice() {}
}

/** When the wake-up alarm next fires (design E2 §1.4): at the due time, an hour after a verdict that may clear, never after a terminal one. */
internal object PairingAlarmPlan {
    const val RETRY_MS = PairingRefreshPolicy.HOUR_MS

    /** The refresh starts a day before Android forgets the key. */
    fun dueAt(lastWall: Long, limitMs: Long): Long = lastWall + limitMs - PairingRefreshPolicy.NOTICE_LEAD_MS

    /** An alarm run that could not read the time and had no clock tries again a day later, [PairingRefreshPolicy.UNKNOWN_READS_LIMIT] times. */
    const val UNKNOWN_RETRY_MS = 24 * PairingRefreshPolicy.HOUR_MS

    fun after(verdict: Verdict, dueAt: Long?, nowWall: Long, unknownReads: Int = 0): Long? = when (verdict) {
        Verdict.NOT_DUE -> dueAt
        Verdict.UNKNOWN_CLOCK -> if (unknownReads >= PairingRefreshPolicy.UNKNOWN_READS_LIMIT) null else nowWall + UNKNOWN_RETRY_MS
        Verdict.CALL, Verdict.GATE, Verdict.NETWORK, Verdict.BLOCKED, Verdict.NOT_OUR_ON, Verdict.HIDDEN, Verdict.BACKING_OFF -> nowWall + RETRY_MS
        else -> null
    }

    /** The close pass retries the same way for the same reasons. */
    fun afterClose(verdict: PairingClosePass.Verdict, nowWall: Long): Long? = when (verdict) {
        PairingClosePass.Verdict.CALL, PairingClosePass.Verdict.BACKING_OFF -> nowWall + PairingClosePass.RETRY_ALARM_MS
        PairingClosePass.Verdict.NETWORK, PairingClosePass.Verdict.GATE, PairingClosePass.Verdict.BLOCKED, PairingClosePass.Verdict.NOT_OUR_ON -> nowWall + RETRY_MS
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

    /** A worker pass or a join: a leftover listener is closed (never a new one opened), and nothing else. */
    suspend fun closeOnly(env: RefreshEnv, steps: HopSteps, clock: PairingClock) {
        if (clock.marker().stage != HopStage.ARM_SENT) return
        if (!closeLeftover(Trigger.ALARM, env, steps, clock)) planAfterClose(env, clock)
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
        // A clock that is absent (an upgrade, a phone that never read) plans a READ in an hour, never a hop in a minute: the alarm reads the true time
        // after it connects and fires only if that says it is due (round 2 H1).
        val at = when {
            d.verdict == Verdict.RUN && last == null -> now + PairingRefreshPolicy.HOUR_MS
            d.verdict == Verdict.RUN -> now + SOON_MS
            d.verdict == Verdict.BACKING_OFF -> backingOffUntil(env, clock, now)
            else -> PairingAlarmPlan.after(d.verdict, due, now, clock.unknownReads())
        }
        tell(env, clock, d.verdict, false, last, d.limitAssumed, readFound = false)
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
        if (clock.marker().stage == HopStage.ARM_SENT && !closeLeftover(trigger, env, steps, clock)) {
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
            replan(env, nextAfterSkip(env, clock, decision.verdict, due))
            return
        }
        val via = if (trigger == Trigger.ALARM) PairingHop.Via.ALARM else PairingHop.Via.CALL_END
        val outcome = PairingHop.run(via, read, steps, clock) { fresh -> PairingRefreshPolicy.clockVerdict(env.inputs(trigger, fresh)) }
        val newLast = clock.lastKeyAuthWall()
        when (outcome) {
            is PairingHop.Outcome.Done -> {
                clock.setFailedHops(0)
                clock.setUnknownReads(0)
                env.clearNotice()
            }
            is PairingHop.Outcome.Skipped -> {
                if (outcome.verdict == Verdict.UNKNOWN_CLOCK) clock.setUnknownReads(clock.unknownReads() + 1)
                val due = newLast?.let { PairingAlarmPlan.dueAt(it, env.effectiveLimitMs()) }
                tell(env, clock, outcome.verdict, false, newLast, decision.limitAssumed, readFound = newLast != null && clock.source() == ClockSource.READ)
                replan(env, nextAfterSkip(env, clock, outcome.verdict, due))
                return
            }
            else -> {
                val failed = outcome is PairingHop.Outcome.Failed || outcome is PairingHop.Outcome.Ineffective
                if (outcome is PairingHop.Outcome.Failed) clock.setFailedHops(clock.failedHops() + 1)
                tell(env, clock, Verdict.RUN, failed, (read as? PairingRead.Found)?.lastConnectionMs ?: newLast, decision.limitAssumed, read is PairingRead.Found)
            }
        }
        replan(
            env,
            when {
                outcome is PairingHop.Outcome.Done && newLast != null -> PairingAlarmPlan.dueAt(newLast, env.effectiveLimitMs())
                outcome is PairingHop.Outcome.Failed || outcome is PairingHop.Outcome.Ineffective ->
                    env.nowWall() + PairingRefreshPolicy.backoffMs(clock.failedHops())
                else -> env.nowWall() + PairingAlarmPlan.RETRY_MS
            },
        )
    }

    private fun nextAfterSkip(env: RefreshEnv, clock: PairingClock, verdict: Verdict, due: Long?): Long? =
        if (verdict == Verdict.BACKING_OFF) backingOffUntil(env, clock, env.nowWall())
        else PairingAlarmPlan.after(verdict, due, env.nowWall(), clock.unknownReads())

    /** True when the marker was only stale (another boot) and the pass goes on as an ordinary one. */
    private suspend fun closeLeftover(trigger: Trigger, env: RefreshEnv, steps: HopSteps, clock: PairingClock): Boolean {
        val decision = PairingClosePass.decide(env.closeInputs())
        when (decision.verdict) {
            PairingClosePass.Verdict.OFFLINE_RECORDING -> {
                // The user turned off-Wi-Fi recording on: the listener is theirs now, so it stays and the marker goes.
                clock.setMarker(HopMarker(HopStage.NONE, clock.marker().bootCount))
                env.say("marker-offline", SafeLine.of(WdLines.PR_MARKER_CLEARED_OFFLINE))
                return true
            }
            PairingClosePass.Verdict.CLEAR_MARKER -> {
                clock.setMarker(HopMarker(HopStage.NONE, clock.marker().bootCount))
                env.say("marker-cleared", SafeLine.of(WdLines.PR_MARKER_CLEARED_BOOT))
                return true
            }
            PairingClosePass.Verdict.RUN -> {
                // The residual of C+: a call that came before the next trusted join reopened the listener for that call; said, then closed.
                if (trigger == Trigger.CALL_END) env.say("residual", SafeLine.of(WdLines.PR_RESIDUAL))
                env.say("close-run", SafeLine.of(WdLines.PR_CLOSE_PASS, Arg.code(decision.verdict)))
                PairingClosePass.run(decision.needsWirelessDebugging, steps, clock)
            }
            else -> env.say("close-${decision.verdict}", SafeLine.of(WdLines.PR_CLOSE_PASS, Arg.code(decision.verdict)))
        }
        return false
    }

    private fun planAfterClose(env: RefreshEnv, clock: PairingClock) {
        val marker = clock.marker()
        if (marker.stage == HopStage.ARM_SENT) {
            val verdict = PairingClosePass.decide(env.closeInputs()).verdict
            // A stood-down close pass must not take the refresh's alarm with it: the refresh itself waits for the marker, the alarm stays planned.
            if (verdict != PairingClosePass.Verdict.STOOD_DOWN) {
                replan(env, PairingAlarmPlan.afterClose(verdict, env.nowWall()))
                return
            }
        }
        replan(env, clock.lastKeyAuthWall()?.let { PairingAlarmPlan.dueAt(it, env.effectiveLimitMs()) })
    }

    /**
     * The warning layer (design E2 §1.8, coordinator round 1b): in the last day, for a cause the user can fix, once per cycle, and "Stay paired for
     * good" is offered once more through the Home question (the notice's tap lands there).
     */
    private fun tell(env: RefreshEnv, clock: PairingClock, verdict: Verdict, hopFailed: Boolean, last: Long?, limitAssumed: Boolean, readFound: Boolean) {
        if (last == null) return
        val deadline = last + env.effectiveLimitMs()
        // The user is told only on proof (round 2 M5): the time came from our own key's entry in dumpsys adb, and the limit is a real setting.
        val proven = readFound || clock.source() == ClockSource.READ
        val failing = hopFailed || clock.failedHops() >= PairingRefreshPolicy.FAILED_NOTICE_AFTER
        if (!PairingNoticePolicy.decide(verdict, failing, deadline - env.nowWall(), clock.noticeFor(), last, proven, limitAssumed)) return
        clock.setNoticeFor(last)
        clock.setOfferPending(true)
        env.postNotice(deadline)
    }

    private fun replan(env: RefreshEnv, at: Long?) {
        if (at == null) env.cancelAlarm() else env.rearmAt(at)
    }
}
