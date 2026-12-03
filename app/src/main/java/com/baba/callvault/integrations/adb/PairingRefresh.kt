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

    fun after(verdict: Verdict, dueAt: Long?, nowWall: Long): Long? = when (verdict) {
        Verdict.NOT_DUE -> dueAt
        Verdict.CALL, Verdict.GATE, Verdict.NETWORK, Verdict.BLOCKED, Verdict.NOT_OUR_ON, Verdict.HIDDEN, Verdict.BACKING_OFF -> nowWall + RETRY_MS
        else -> null
    }

    /** The close pass retries the same way for the same reasons. */
    fun afterClose(verdict: PairingClosePass.Verdict, nowWall: Long): Long? = when (verdict) {
        PairingClosePass.Verdict.CALL, PairingClosePass.Verdict.NETWORK, PairingClosePass.Verdict.GATE, PairingClosePass.Verdict.BLOCKED,
        PairingClosePass.Verdict.NOT_OUR_ON, PairingClosePass.Verdict.BACKING_OFF -> nowWall + RETRY_MS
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
        val at = if (d.verdict == Verdict.RUN) now + SOON_MS else PairingAlarmPlan.after(d.verdict, due, now)
        tell(env, clock, d.verdict, false, last)
        if (at == null) {
            if (force || clock.plannedAt() != 0L) { clock.setPlannedAt(0L); env.cancelAlarm() }
            return
        }
        if (!force && clock.plannedAt() > now) return
        clock.setPlannedAt(at)
        env.rearmAt(at)
    }

    suspend fun run(trigger: Trigger, env: RefreshEnv, steps: HopSteps, clock: PairingClock) {
        if (clock.marker().stage == HopStage.ARM_SENT && !closeLeftover(trigger, env, steps, clock)) {
            // Never a new listener while one may still be open; whatever the close pass left, the alarm is planned from it.
            planAfterClose(env, clock)
            return
        }
        val read = env.readTruth()
        val decision = PairingRefreshPolicy.decide(env.inputs(trigger, read))
        if (decision.verdict != Verdict.RUN) {
            env.say("skip-${decision.verdict}", SafeLine.of(WdLines.PR_SKIP, Arg.code(decision.verdict)))
            val last = (read as? PairingRead.Found)?.lastConnectionMs ?: clock.lastKeyAuthWall()
            tell(env, clock, decision.verdict, false, last)
            val due = last?.let { PairingAlarmPlan.dueAt(it, env.effectiveLimitMs()) }
            replan(env, PairingAlarmPlan.after(decision.verdict, due, env.nowWall()))
            return
        }
        val via = if (trigger == Trigger.ALARM) PairingHop.Via.ALARM else PairingHop.Via.CALL_END
        val outcome = PairingHop.run(via, read, steps, clock)
        val newLast = clock.lastKeyAuthWall()
        if (outcome is PairingHop.Outcome.Done) {
            env.clearNotice()
        } else {
            val failed = outcome is PairingHop.Outcome.Failed || outcome is PairingHop.Outcome.Ineffective
            tell(env, clock, Verdict.RUN, failed, (read as? PairingRead.Found)?.lastConnectionMs ?: newLast)
        }
        replan(
            env,
            when {
                outcome is PairingHop.Outcome.Done && newLast != null -> PairingAlarmPlan.dueAt(newLast, env.effectiveLimitMs())
                else -> env.nowWall() + PairingAlarmPlan.RETRY_MS
            },
        )
    }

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
            replan(env, PairingAlarmPlan.afterClose(PairingClosePass.decide(env.closeInputs()).verdict, env.nowWall()))
            return
        }
        replan(env, clock.lastKeyAuthWall()?.let { PairingAlarmPlan.dueAt(it, env.effectiveLimitMs()) })
    }

    /**
     * The warning layer (design E2 §1.8, coordinator round 1b): in the last day, for a cause the user can fix, once per cycle, and "Stay paired for
     * good" is offered once more through the Home question (the notice's tap lands there).
     */
    private fun tell(env: RefreshEnv, clock: PairingClock, verdict: Verdict, hopFailed: Boolean, last: Long?) {
        if (last == null) return
        val deadline = last + env.effectiveLimitMs()
        if (!PairingNoticePolicy.decide(verdict, hopFailed, deadline - env.nowWall(), clock.noticeFor(), last)) return
        clock.setNoticeFor(last)
        clock.setOfferPending(true)
        env.postNotice(deadline)
    }

    private fun replan(env: RefreshEnv, at: Long?) {
        if (at == null) env.cancelAlarm() else env.rearmAt(at)
    }
}
