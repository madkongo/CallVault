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
    }

    private const val TAG = "CV:CallWatch"
}
