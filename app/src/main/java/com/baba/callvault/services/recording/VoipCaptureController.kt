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
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.services.recording.callswitch.CallSwitchLog
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines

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
     * [expected] names the ONE recorder this sync is for (BabApps #562: the recorder a delivery's ready work belongs to, which a replay may reach
     * after it was replaced). It must still be the held one on entry (before anything is launched) and again right before the arm; otherwise nothing is
     * launched, armed or disarmed here (`REPLACED`) and the held recorder's own delivery does its arm. A sync with no [expected] is for whichever is held.
     *
     * @return true when the policy is wanted AND armed, i.e. VoIP calls (or the far side of a Wi-Fi call) can be recorded.
     */
    fun sync(context: Context, expected: IRecorderService? = null): Boolean {
        if (!isHeld(expected)) return replaced(context)
        val answer = LoopbackArmPolicy.read(context)
        if (!answer.wanted) {
            val service = expected ?: RecorderConnection.service
            val ok = service != null && runCatching { service.disarmVoipCapture() }
                .onFailure { AppLogger.d(TAG, "disarm skipped: ${it.message}") }
                .isSuccess
            tell(context, answer.why, ok)
            return false
        }
        // Wi-Fi calls only (app calls off): a bonus that never launches or revives the recorder, and never arms what the user stopped. It arms the recorder that is
        // connected now; a later bind or a setting change asks again (the arm points).
        if (answer.why == LoopbackArmPolicy.Why.WIFI_BOTH_SIDES) return armConnected(context, expected)
        // The daemon owns the policy, so it has to be up before we can arm anything.
        if (!RecorderBackend.ensureRunning(context)) {
            AppLogger.w(TAG, "VoIP arm deferred: daemon unavailable")
            tell(context, answer.why, false)
            return false
        }
        // The held one may have changed while the start-up check ran: a recorder named by [expected] is armed only while it is still the held one.
        if (!isHeld(expected)) return replaced(context)
        val armed = runCatching { (expected ?: RecorderConnection.service)?.let { armOnce(it) } == true }
            .onFailure { armFailed(context, it) }
            .getOrDefault(false)
        if (!armed) {
            AppLogger.w(TAG, "VoIP capture unavailable on this device (policy refused)")
        }
        tell(context, answer.why, armed)
        return armed
    }

    /**
     * The arm itself. BabApps #562 round 3, F1: on a fresh binder the arm is now the FIRST transaction (it runs before the host pid read that used to warm
     * the recorder's proof of who we are), so the recorder may answer "identity check timed out" while its package read is still pending. That answer is
     * asked once more after a short pause, the same retry the host pid read and the starts use; a second timeout fails the arm as before (told by the
     * caller's arm-state line). Not told on Home ([RecorderIdentityRetry.call] tell = false): an arm is not a start.
     */
    private fun armOnce(service: IRecorderService): Boolean =
        com.baba.callvault.server.RecorderIdentityRetry.call(tell = false) { service.armVoipCapture() }

    /** Why an arm threw (a second identity timeout, a dead binder), on the always-on log: the arm-state line after it says only that it failed. */
    private fun armFailed(context: Context, t: Throwable) {
        AppLogger.w(TAG, "armVoipCapture failed: ${t.message}")
        runCatching { CallEndLog.record(context, SafeLine.of(CallEndLines.VOIP_ARM_FAILED, Arg.failure(t))) }
    }

    /** True when no recorder is named, or the named one is still the held one (by binder, so a wrapper of the same recorder counts). */
    private fun isHeld(expected: IRecorderService?): Boolean =
        expected == null || RecorderConnection.service?.asBinder() === expected.asBinder()

    /** GONE when no recorder is held at all (it died), REPLACED when another one is: the two read differently in a report. */
    private fun replaced(context: Context): Boolean {
        tell(context, if (RecorderConnection.service == null) LoopbackArmPolicy.Why.GONE else LoopbackArmPolicy.Why.REPLACED, false)
        return false
    }

    private fun armConnected(context: Context, expected: IRecorderService?): Boolean {
        if (AppPreferences(context).getRecordingState() == RecordingState.STOPPED) {
            tell(context, LoopbackArmPolicy.Why.RECORDING_STOPPED, false)
            return false
        }
        val service = expected ?: RecorderConnection.service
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
        if (!isHeld(expected)) return replaced(context)
        val armed = runCatching { armOnce(service) }
            .onFailure { armFailed(context, it) }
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
