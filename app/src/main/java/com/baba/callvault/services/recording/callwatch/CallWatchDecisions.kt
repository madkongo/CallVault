/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

import android.content.Context
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.callwatch.AppDecision
import com.baba.callvault.server.callwatch.CallWatchSessions
import com.baba.callvault.services.call.CarrierDecision
import com.baba.callvault.utils.AppLogger

/**
 * The app's decision for its carrier call, sent to the recorder's watch (design 2026-12-10 §5.4): one-way `noteCallDecision`, right after
 * the app decides; its failure changes nothing in the app's path. A SKIP while a watch session records this call discards that session
 * (the recorder stops its own session; the file is deleted at adoption, never published). Nothing at all while the switch is off.
 */
object CallWatchDecisions {
    fun of(code: CarrierDecision.Code): AppDecision = when (code) {
        CarrierDecision.Code.MASTER_OFF, CarrierDecision.Code.CALLS_OFF, CarrierDecision.Code.OFFER_QUIET -> AppDecision.SKIP
        CarrierDecision.Code.RECORD -> AppDecision.RECORDING
        CarrierDecision.Code.RECORD_AT_ANSWER -> AppDecision.DEFER_ANSWER
        CarrierDecision.Code.OFFER -> AppDecision.OFFER
    }

    fun note(context: Context, code: CarrierDecision.Code) {
        if (!CallWatchSwitch.isOn(context)) return
        val svc = RecorderConnection.service ?: return
        val gate = CallWatchGate.forService(context, svc)
        val decision = of(code)
        runCatching {
            gate.ask(svc) { it.noteCallDecision(System.currentTimeMillis(), decision.name) }
            if (decision == AppDecision.SKIP) {
                gate.ask(svc) { s -> CallWatchSessions.live(s.callWatchSession())?.takeIf { it.state == CallWatchSessions.State.RECORDING }?.let { s.discardWatchSession(it.id) } }
            }
        }.onFailure { AppLogger.w(TAG, "call watch: the decision did not reach the recorder (${it.javaClass.simpleName})") }
        adoptAfterCall(context.applicationContext, svc)
    }

    /**
     * §5.7: adoption also runs after a call while the app is alive (it gets no fresh binder then, so the connect-time run never comes): a
     * few bounded tries after the decision, ending early once the recorder holds no watch session. Also after a fresh binder that finds a
     * watch session still live or ending (the app came back mid-call): the connect-time run cannot adopt it yet. Calls longer than the last try are
     * adopted at the next app start or fresh binder.
     */
    internal fun adoptAfterCall(
        context: Context, svc: com.baba.callvault.server.IRecorderService,
        /** The switch-off flow passes the level-only gate: the session it left live is adopted once it ends (§5.18, review M2). */
        gate: CallWatchGate = CallWatchGate.forService(context, svc),
    ) {
        Thread({
            for (at in ADOPT_AFTER_MS) {
                runCatching { Thread.sleep(at) }.onFailure { return@Thread }
                val left = runCatching { gate.ask(svc) { CallWatchSessions.parse(it.callWatchSession()) } }.getOrNull() ?: return@Thread
                if (left.isEmpty()) return@Thread
                CallWatchAdoption.run(context, svc, gate)
            }
        }, "cv-callwatch-adopt").apply { isDaemon = true; start() }
    }

    /** Gaps between the tries: 1 min, then 3, 10 and 30 min (a live session's end needs 35 s of quiet after its IDLE). */
    private val ADOPT_AFTER_MS = longArrayOf(60_000L, 180_000L, 600_000L, 1_800_000L)

    private const val TAG = "CV:CallWatch"
}
