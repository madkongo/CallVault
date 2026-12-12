/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.telephony.TelephonyManager
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SessionLines

/**
 * PhoneStateReceiver is a [BroadcastReceiver] that listens for phone call state changes INTENTS.
 * It extracts the relevant extras from the intent and forwards them to [CallSessionManager], which owns the recording decision logic.
 *
 * It is registered in AndroidManifest.xml to receive [TelephonyManager.ACTION_PHONE_STATE_CHANGED]
 * broadcasts. Android delivers this broadcast whenever a call starts ringing, is answered, or ends.
 *
 * **Note on "Double Broadcast" Behavior**:
 * As stated in [TelephonyManager.ACTION_PHONE_STATE_CHANGED] KDoc, the system sends two broadcasts for a single state transition:
 * 1. The first one always happen, and it has a null phone number.
 * 2. A second broadcast is received if the app has the READ_CALL_LOG permission, but this time containing the phone number.
 *
 * **Note on Phone Number Retrieval**:
 * Currently, we "cheats" and use the deprecated [TelephonyManager.EXTRA_INCOMING_NUMBER] to get the phone number (valid in the second broadcast!). If google ever fully discontinues this extra, we will need to
 * do call log polling (meaning whe will need to wait for the call to end, then query the latest phone number from the call log). This is not ideal, prone to race conditions. The other, preferred alternative
 * would be to use a privileged shell and call a hidden api to get that data, but I'm unsure now, will make an issue.
 * For every new Android releases, we must ensure they still send the EXTRA here:
 * Android 16: https://cs.android.com/android/platform/superproject/+/android-16.0.0_r4:frameworks/base/services/core/java/com/android/server/TelephonyRegistry.java;l=4349-4351
 * Android 11: https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/services/core/java/com/android/server/TelephonyRegistry.java;l=2566-2568
 */
class PhoneStateReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "CV:PhoneStateReceiver"

        /** The broadcast's state as a word of ours; [state] is one [callState] answered (never foreign text). */
        private fun stateWord(state: Int): SessionLines = when (state) {
            TelephonyManager.CALL_STATE_RINGING -> SessionLines.STATE_RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> SessionLines.STATE_OFFHOOK
            else -> SessionLines.STATE_IDLE
        }

        private fun callState(extra: String): Int? = when (extra) {
            TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
            TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
            else -> null
        }
    }

    /**
     * Called by the Android framework when a phone-state change broadcast is received.
     *
     * @param context The [Context] in which the receiver is running.
     * @param intent  The [Intent] being received; must carry action
     *                [TelephonyManager.ACTION_PHONE_STATE_CHANGED].
     */
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != TelephonyManager.ACTION_PHONE_STATE_CHANGED &&
            action != ActiveCallSim.ACTION_SUBSCRIPTION_PHONE_STATE
        ) return
        // The plain PHONE_STATE broadcast is device-wide and carries no SIM. The per-SIM one
        // (SUBSCRIPTION_PHONE_STATE) carries slot and subscription. Both are logged in full.
        ActiveCallSim.logExtras(action, intent)
        // EXTRA_STATE is one of "IDLE", "RINGING", or "OFFHOOK".
        // Security review 2.5.2, L3: a ROM that sends the broadcast without its state used to throw here, which ends the whole process
        // and a recording in progress with it. Unknown state changes nothing: the recording goes on, and the always-on log says so.
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: run {
            CallEndLog.record(context, SafeLine.of(SessionLines.STATE_EXTRA_MISSING))
            return
        }
        // The per-SIM broadcast also fires for the SIM that is NOT in the call, and that one says IDLE.
        // Driving the session from it ends the call while it is still up, or starts a standby that the
        // real end never stops. It only names the SIM. The device-wide PHONE_STATE runs the session.
        when (SimPhoneState.role(action, state)) {
            SimPhoneState.Role.HINT -> ActiveCallSim.hintFrom(context, intent)?.let {
                CallSessionManager.getInstance(context).noteSimHint(it)
            }
            SimPhoneState.Role.IGNORE -> return
            SimPhoneState.Role.SESSION -> Unit
        }
        if (action == ActiveCallSim.ACTION_SUBSCRIPTION_PHONE_STATE) return

        // EXTRA_INCOMING_NUMBER is set for both incoming and outgoing calls (I know the naming is confusing), but there is a nuance.
        // See this class KDoc comment "Double Broadcast" for more information on this. The first broadcast is always null.
        // NOTE: According to the Android source code, in case of "Double Broadcast", if the incoming number is anonymous, it should be an empty string.
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)

        val simHint = ActiveCallSim.hintFrom(context, intent)
        AppLogger.v(TAG, "Raw broadcast received: state=$state number=$number simHint=$simHint")

        // During the post-boot window, CallMonitorService holds a LIVE telephony listener and is the
        // authoritative call-state source. The PHONE_STATE broadcast can be delivered seconds late on a
        // freshly-booted system (after the call has already ended), which would otherwise spawn a stale
        // session for a call that's over. So while the live listener is active, defer to it.
        //
        // The broadcast's NUMBER is still wanted: the listener has none (#265). It is handed on only with proof that it
        // belongs to the call the listener is following (BroadcastEpisodes: episode counters, phase, no waiting call,
        // age); the state itself is still ignored. Counting goes on for every broadcast, number or not.
        if (CallMonitorService.isListening) {
            AppLogger.v(TAG, "CallMonitorService active; deferring to the live listener (broadcast state ignored)")
            val stateInt = callState(state) ?: return
            when (val verdict = BroadcastEpisodes.process.onBroadcast(stateInt, number, SystemClock.elapsedRealtime())) {
                is BroadcastEpisodes.Verdict.Attach -> {
                    CallEndLog.record(context, SafeLine.of(SessionLines.BROADCAST_PROVEN, Arg.line(SafeLine.of(stateWord(stateInt)))))
                    CallSessionManager.getInstance(context).handlePhoneState(state, verdict.number, numberProven = true)
                }
                is BroadcastEpisodes.Verdict.Ignore -> verdict.failedCheck?.let {
                    CallEndLog.record(context, SafeLine.of(SessionLines.BROADCAST_NOT_PROVEN, Arg.line(SafeLine.of(it.line))))
                }
            }
            return
        }

        // Forward the phone state and number to the session manager.
        // We now forward everything (including null) to let the CallSessionManager handle the Verification Window.
        CallSessionManager.getInstance(context).handlePhoneState(state, number, simHint)
    }
}
