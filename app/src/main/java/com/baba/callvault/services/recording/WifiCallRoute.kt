/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.telephony.TelephonyManager
import com.baba.callvault.server.RecorderConnection

/**
 * Which capture a carrier call should use (#45).
 *
 * On a Samsung Wi-Fi call the VOICE_CALL source has no far side. The phone sits in
 * MODE_IN_COMMUNICATION and plays the far side as a USAGE_VOICE_COMMUNICATION player, which our
 * app-call capture (loopback mix + mic) can record. Upstream ShizuCallRecorder #136 recorded both
 * sides that way on a Galaxy S25 Ultra.
 *
 * The switch happens only when every condition holds. Anything else keeps today's capture, so an
 * ordinary modem call (IN_CALL, no voice-comm player) is never touched.
 */
object WifiCallRoute {

    /** Log tag for every route decision, switch and end line. */
    const val TAG = "CV:WifiRoute"

    /**
     * How long after the carrier capture starts a switch is still allowed. Samsung reaches
     * IN_COMMUNICATION ~350 ms after OFFHOOK; later, the mode is someone else's (a held call, a
     * WhatsApp call taken on top). It also bounds the audio a switch can discard.
     */
    const val SWITCH_WINDOW_MS = 5_000L

    enum class Route { CALL_SOURCE, APP_CALL_MIX }

    enum class Reason {
        WIFI_CALL,
        /** 2.5.1's own path cannot switch this call (no IN_CALL first and no player, or app-call recording off), but Telecom lists the carrier call as a Wi-Fi call (#695). */
        WIFI_CALL_PROVEN,
        ALREADY_SWITCHED,
        NOT_MANAGED,
        WINDOW_PASSED,
        MODE_NOT_IN_COMMUNICATION,
        /** No voice player, and the mode never went through IN_CALL first: likely an app call already up. */
        NO_IN_CALL_BEFORE,
        APP_CALL_HELD,
        APP_CALLS_OFF,
        DAEMON_DOWN,
        /** Everything else said switch; only Samsung is known to need it. Logged, never acted on. */
        NOT_SAMSUNG,
    }

    data class Decision(val route: Route, val reason: Reason)

    data class Inputs(
        val mode: Int,
        /** Telecom has a managed (carrier) call up. */
        val managedCall: Boolean,
        /** Active players with usage VOICE_COMMUNICATION. Logged; not a condition since 2026-11-08 (#45). */
        val voiceCallPlayers: Int,
        /** App-call recording is on, so its capture policy is armed (2.5.1's term, for [Reason.WIFI_CALL]). */
        val voipArmed: Boolean,
        val daemonConnected: Boolean,
        /** One-way latch: once switched, never again (and never back). */
        val alreadySwitched: Boolean,
        /** An app call is held open behind this phone call; the daemon is busy with it. */
        val appCallHeld: Boolean,
        /** Time since the carrier capture started; 0 at START. */
        val msSinceCaptureStart: Long,
        val isSamsung: Boolean,
        /** This call's mode was IN_CALL at some earlier check, before it flipped to IN_COMMUNICATION. */
        val inCallSeenFirst: Boolean = false,
        /** The loopback policy is wanted (app calls on, or "Record Wi-Fi calls with both sides"; [LoopbackArmPolicy]): the term of [Reason.WIFI_CALL_PROVEN] only (#695 review r1 M2). */
        val armWanted: Boolean = false,
        /** The "Record Wi-Fi calls with both sides" setting itself. Logged only; [armWanted] is what decides. */
        val bothSidesSetting: Boolean = false,
        /** False when the audio state could not be read: [mode] and [voiceCallPlayers] are then only defaults, and the log says so. */
        val audioRead: Boolean = true,
    )

    /**
     * [wifiProof] is asked only on a Samsung call where it is the last thing missing (#695): IN_COMMUNICATION, the loopback policy wanted, everything else
     * ready, and 2.5.1's own path unable to switch the call. Null (the start, the main thread) never proves anything.
     */
    fun decide(i: Inputs, wifiProof: (() -> Boolean)? = null): Decision {
        fun stay(reason: Reason) = Decision(Route.CALL_SOURCE, reason)
        if (i.alreadySwitched) return stay(Reason.ALREADY_SWITCHED)
        if (!i.managedCall) return stay(Reason.NOT_MANAGED)
        if (i.msSinceCaptureStart > SWITCH_WINDOW_MS) return stay(Reason.WINDOW_PASSED)
        // The mode alone marks a Samsung Wi-Fi call: a carrier call that flips to IN_COMMUNICATION. A
        // voice-comm player is NOT required (#45, 2026-11-08): on the Galaxy Z Fold2 the far side plays
        // from a native track inside system_server that is never listed as a player (vcPlay=0 all call),
        // yet the app-call capture records both sides there. The S24/S25 do list one; both now switch.
        // voiceCallPlayers stays an input for the log line only.
        if (i.mode != AudioManager.MODE_IN_COMMUNICATION) return stay(Reason.MODE_NOT_IN_COMMUNICATION)
        // Without a player, the mode must have FLIPPED: IN_CALL first, then IN_COMMUNICATION, as the Fold2's
        // Wi-Fi calls do (~0.6 s in). An app call that is up but not recorded (ignored caller, unanswered
        // "Ask me") holds IN_COMMUNICATION from before the phone call; switching then would cost the phone
        // call its far side. Review 2026-11-08, HIGH-2.
        // #695: when that path cannot switch a Samsung call (IN_COMMUNICATION from the first read, or app-call recording off), Telecom's own Wi-Fi
        // property of the carrier call is the proof instead, asked last. Every other maker stays exactly as before.
        val shipped = i.voiceCallPlayers >= 1 || i.inCallSeenFirst
        if (!shipped && !i.isSamsung) return stay(Reason.NO_IN_CALL_BEFORE)
        if (i.appCallHeld) return stay(Reason.APP_CALL_HELD)
        val ownPath = shipped && i.voipArmed
        if (!ownPath && !(i.isSamsung && i.armWanted)) return stay(Reason.APP_CALLS_OFF)
        if (!i.daemonConnected) return stay(if (shipped && !ownPath) Reason.APP_CALLS_OFF else Reason.DAEMON_DOWN)
        if (!i.isSamsung) return stay(Reason.NOT_SAMSUNG)
        if (ownPath) return Decision(Route.APP_CALL_MIX, Reason.WIFI_CALL)
        if (wifiProof?.invoke() == true) return Decision(Route.APP_CALL_MIX, Reason.WIFI_CALL_PROVEN)
        return stay(if (shipped) Reason.APP_CALLS_OFF else Reason.NO_IN_CALL_BEFORE)
    }

    /** A decision and what it was made from, as logged. */
    data class Observation(val decision: Decision, val seen: String)

    fun isWorthLogging(previous: Observation?, current: Observation): Boolean = previous != current

    /** Reads the live inputs; the caller supplies its own state and settings. */
    fun snapshot(
        context: Context,
        alreadySwitched: Boolean,
        voipEnabled: Boolean,
        msSinceCaptureStart: Long,
    ): Pair<Inputs, String> {
        val am = context.getSystemService(AudioManager::class.java)
        val probe = am?.let { runCatching { VoipEndProbe.capture(it) }.getOrNull() }
        val inputs = Inputs(
            mode = probe?.mode ?: AudioManager.MODE_NORMAL,
            managedCall = VoipTelephonyGate.managedCallInProgress(context),
            voiceCallPlayers = probe?.voiceCallPlayers ?: 0,
            voipArmed = voipEnabled,
            daemonConnected = RecorderConnection.isConnected,
            alreadySwitched = alreadySwitched,
            appCallHeld = VoipRecordingCoordinator.isRecording,
            msSinceCaptureStart = msSinceCaptureStart,
            isSamsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true),
            audioRead = probe != null,
        )
        val seen = (probe?.let { VoipEndProbe.describe(it) } ?: "mode=unknown") +
            " managed=${inputs.managedCall} voiceNet=${voiceNetworkName(context)}"
        return inputs to seen
    }

    /** The voice network class for the #393 start line: IWLAN, UNKNOWN or the rest. */
    fun voiceNetworkClass(context: Context): String = voiceNetworkName(context).let { if (it == "IWLAN") "IWLAN" else if (it.startsWith("unknown", true) || it.isEmpty()) "UNKNOWN" else "MOBILE" }

    /** Log only: IWLAN is the hint that the call runs over Wi-Fi. Never a decision input. */
    @SuppressLint("MissingPermission") // READ_PHONE_STATE is held; a refusal is caught below.
    private fun voiceNetworkName(context: Context): String = runCatching {
        when (val type = context.getSystemService(TelephonyManager::class.java)?.voiceNetworkType) {
            TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
            TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
            TelephonyManager.NETWORK_TYPE_NR -> "NR"
            TelephonyManager.NETWORK_TYPE_UNKNOWN -> "UNKNOWN"
            null -> "n/a"
            else -> "type$type"
        }
    }.getOrElse { "unreadable" }
}
