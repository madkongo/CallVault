/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.annotation.SuppressLint

/**
 * Whether a call is in progress or ringing, from every signal the app has, for callers that must not disturb the
 * recorder then (the stuck-microphone heal, review C54; the death budget, review R7).
 *
 * Deliberately wide: a false "yes" only makes those callers more conservative. The signals that miss a ringing app
 * call on their own (audio mode still NORMAL, no Telecom call, no recording yet) are covered by
 * [VoipRingMemory.anyRingActive] and the device call state, which self-managed calls do move to RINGING/OFFHOOK
 * (see [VoipTelephonyGate]). [TelecomManager.isInCall] is only ever a positive signal here, never a negative one
 * (see [CallEvidence]).
 */
object CallActivity {

    data class Inputs(
        val recordingNoticeHeld: Boolean,
        val voipRecording: Boolean,
        val audioModeInCall: Boolean,
        val managedCall: Boolean,
        val telecomInCall: Boolean,
        val deviceCallNotIdle: Boolean,
        val appCallRinging: Boolean,
    )

    fun isActive(inputs: Inputs): Boolean = with(inputs) {
        recordingNoticeHeld || voipRecording || audioModeInCall || managedCall ||
            telecomInCall || deviceCallNotIdle || appCallRinging
    }

    fun isActive(context: Context): Boolean = isActive(read(context))

    /** Audio mode and ringing can outlive the call that owned the recording. */
    internal fun retryCallActive(managed: Boolean?, offHook: Boolean?) = managed == true || offHook == true

    @SuppressLint("MissingPermission")
    fun retryCallActive(context: Context): Boolean {
        @Suppress("DEPRECATION")
        val state = runCatching { context.getSystemService(TelephonyManager::class.java)?.callState }.getOrNull()
        return retryCallActive(VoipTelephonyGate.managedCallOrNull(context), state?.let { it == TelephonyManager.CALL_STATE_OFFHOOK })
    }

    /**
     * Whether the phone's own call state still says a call is up: Telecom, the telephony state or the audio mode. Null when none
     * of the three could be read. Deliberately without our own notice or any app call: this asks about the line, for the
     * resilient recording's "was that the hang-up?" check (review C33).
     */
    // READ_PHONE_STATE may be missing: runCatching turns the SecurityException into null, which callers read as "unknown" (lint MissingPermission, BabApps #444).
    @SuppressLint("MissingPermission")
    fun deviceCallStillUp(context: Context): Boolean? {
        val telecom = runCatching { context.getSystemService(TelecomManager::class.java)?.isInCall }.getOrNull()
        @Suppress("DEPRECATION")
        val telephony = runCatching { context.getSystemService(TelephonyManager::class.java)?.callState }.getOrNull()
            ?.let { it != TelephonyManager.CALL_STATE_IDLE }
        val mode = runCatching { context.getSystemService(AudioManager::class.java)?.mode }.getOrNull()
            ?.let { it != AudioManager.MODE_NORMAL }
        val reads = listOfNotNull(telecom, telephony, mode)
        return if (reads.isEmpty()) null else reads.any { it }
    }

    /** The audio mode as one tri-state reading (G10 §4.1). */
    enum class AudioModeRead { NORMAL, NOT_NORMAL, UNREAD }

    /**
     * Each signal [read] merges, kept apart and tri-state (G10 §4.1, M5): `true`, `false`, or null for UNREAD (threw, a
     * permission missing, no service). The in-process signals (our notice, our VoIP recording, the VoIP ring memory) are
     * always READ. Read-only and additive: [isActive] and [read] are unchanged.
     */
    data class CallSignals(
        val recordingNotice: Boolean?,
        val voipRecording: Boolean?,
        val audioMode: AudioModeRead,
        val managedCall: Boolean?,
        val telecomInCall: Boolean?,
        val telephonyNotIdle: Boolean?,
        val voipRing: Boolean?,
    ) {
        /** The strong signals by name (everything but the audio mode), for the transcription yield's episode store. */
        val strong: Map<String, Boolean?>
            get() = linkedMapOf(
                "notice" to recordingNotice, "voip" to voipRecording, "managed" to managedCall,
                "telecom" to telecomInCall, "telephony" to telephonyNotIdle, "ring" to voipRing,
            )
    }

    /**
     * Every signal of [read], tri-state, for the transcription yield (G10 §4.1). In-process binder reads only: no spawn, no
     * thread. Never throws.
     */
    // READ_PHONE_STATE may be missing: runCatching turns the SecurityException into null, which is UNREAD (BabApps #444).
    @SuppressLint("MissingPermission")
    fun readDetailed(context: Context): CallSignals = CallSignals(
        recordingNotice = SharedStatusNotice.isHeldByRecording,
        voipRecording = VoipRecordingCoordinator.isRecording,
        audioMode = when (runCatching { context.getSystemService(AudioManager::class.java)?.mode }.getOrNull()) {
            null -> AudioModeRead.UNREAD
            AudioManager.MODE_NORMAL -> AudioModeRead.NORMAL
            else -> AudioModeRead.NOT_NORMAL
        },
        managedCall = VoipTelephonyGate.managedCallOrNull(context),
        telecomInCall = runCatching { context.getSystemService(TelecomManager::class.java)?.isInCall }.getOrNull(),
        telephonyNotIdle = runCatching {
            @Suppress("DEPRECATION")
            context.getSystemService(TelephonyManager::class.java)?.callState
        }.getOrNull()?.let { it != TelephonyManager.CALL_STATE_IDLE },
        voipRing = VoipRingMemory.anyRingActive(SystemClock.elapsedRealtime()),
    )

    // READ_PHONE_STATE may be missing: runCatching turns the SecurityException into null, which callers read as "unknown" (lint MissingPermission, BabApps #444).
    @SuppressLint("MissingPermission")
    private fun read(context: Context) = Inputs(
        // The carrier recording service holds the shared notification for as long as it is in the foreground,
        // including a ringing call it is only offering to record.
        recordingNoticeHeld = SharedStatusNotice.isHeldByRecording,
        voipRecording = VoipRecordingCoordinator.isRecording,
        audioModeInCall = runCatching { context.getSystemService(AudioManager::class.java)?.mode }.getOrNull()
            ?.let { it != AudioManager.MODE_NORMAL } == true,
        managedCall = VoipTelephonyGate.managedCallInProgress(context),
        telecomInCall = runCatching { context.getSystemService(TelecomManager::class.java)?.isInCall }.getOrNull() == true,
        deviceCallNotIdle = runCatching {
            @Suppress("DEPRECATION")
            context.getSystemService(TelephonyManager::class.java)?.callState
        }.getOrNull()?.let { it != TelephonyManager.CALL_STATE_IDLE } == true,
        appCallRinging = VoipRingMemory.anyRingActive(SystemClock.elapsedRealtime()),
    )
}
