/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.services.recording.callswitch.CallSwitchLog
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger

/**
 * Keeps the daemon's loopback capture policy armed whenever it is wanted (app calls on, or carrier recording with Wi-Fi calls recorded with both sides).
 *
 * The policy has to be registered BEFORE a VoIP call's audio track is created — Android fixes a
 * track's routing at creation, so arming once a call is under way leaves it permanently unattached and
 * the recording comes out silent rather than merely clipped. There is therefore no "arm on call start"
 * option: it is armed when the user enables the feature, re-armed whenever the daemon is (re)launched,
 * and left armed. That costs nothing while idle — measured on-device, an armed policy holds no wakelock
 * and no active record track, so the phone still sleeps normally.
 */
object VoipCaptureController {
    private const val TAG = "CV:VoipCtl"

    /**
     * Brings the policy into line with what is wanted ([LoopbackArmPolicy]: app calls on, or carrier recording on with Wi-Fi calls recorded with both
     * sides). Blocking (binder + possibly a daemon launch), so call it off the main thread. Says its state in the always-on log, once per call to it.
     *
     * @return true when the policy is wanted AND armed, i.e. VoIP calls (or the far side of a Wi-Fi call) can be recorded.
     */
    fun sync(context: Context): Boolean {
        val answer = LoopbackArmPolicy.read(context)
        if (!answer.wanted) {
            val service = RecorderConnection.service
            val ok = service != null && runCatching { service.disarmVoipCapture() }
                .onFailure { AppLogger.d(TAG, "disarm skipped: ${it.message}") }
                .isSuccess
            tell(context, answer.why, ok)
            return false
        }
        // Wi-Fi calls only (app calls off): a bonus that never launches or revives the recorder, and never arms what the user stopped. It arms the recorder that is
        // connected now; a later bind or a setting change asks again (the arm points).
        if (answer.why == LoopbackArmPolicy.Why.WIFI_BOTH_SIDES) return armConnected(context)
        // The daemon owns the policy, so it has to be up before we can arm anything.
        if (!RecorderBackend.ensureRunning(context)) {
            AppLogger.w(TAG, "VoIP arm deferred: daemon unavailable")
            tell(context, answer.why, false)
            return false
        }
        val armed = runCatching { RecorderConnection.service?.armVoipCapture() == true }
            .onFailure { AppLogger.w(TAG, "armVoipCapture failed: ${it.message}") }
            .getOrDefault(false)
        if (!armed) {
            AppLogger.w(TAG, "VoIP capture unavailable on this device (policy refused)")
        }
        tell(context, answer.why, armed)
        return armed
    }

    private fun armConnected(context: Context): Boolean {
        if (AppPreferences(context).getRecordingState() == RecordingState.STOPPED) {
            tell(context, LoopbackArmPolicy.Why.RECORDING_STOPPED, false)
            return false
        }
        val service = RecorderConnection.service
        if (service == null) {
            tell(context, LoopbackArmPolicy.Why.NOT_CONNECTED, false)
            return false
        }
        // r5 M1: never at call time. A recorder that binds DURING a call (a cold start at the ring, a crash restart, an install-over) must not register the loopback policy under a live call: its effect
        // on the call's audio routing is unmeasured (V-7, O-7). The arm waits for the call's end ([resumeDeferred]).
        if (callUp(context)) {
            armDeferred.set(true)
            tell(context, LoopbackArmPolicy.Why.CALL_UP, false)
            return false
        }
        armDeferred.set(false)
        val armed = runCatching { service.armVoipCapture() }
            .onFailure { AppLogger.w(TAG, "armVoipCapture failed: ${it.message}") }
            .getOrDefault(false)
        tell(context, LoopbackArmPolicy.Why.WIFI_BOTH_SIDES, armed)
        return armed
    }

    private val armDeferred = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Whether a carrier call is up now. A seam for tests. */
    internal var callUp: (Context) -> Boolean = { c -> runCatching { VoipTelephonyGate.managedCallInProgress(c) }.getOrDefault(false) }

    /** At a call's end: the arm that was held back during it is done now (r5 M1). Does nothing when none was held back. Blocking (a binder call): not on the main thread. */
    fun resumeDeferred(context: Context) {
        if (armDeferred.compareAndSet(true, false)) sync(context)
    }

    private fun tell(context: Context, why: LoopbackArmPolicy.Why, ok: Boolean) {
        runCatching { CallEndLog.record(context, CallSwitchLog.armState(why, ok)) }
    }

    /** Whether a VoIP recording could start right now — the feature is on and the daemon is reachable. */
    fun isReady(context: Context): Boolean =
        AppPreferences(context).isVoipRecordingEnabled() && RecorderConnection.isConnected
}
