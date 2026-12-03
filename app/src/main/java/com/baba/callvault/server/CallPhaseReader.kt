package com.baba.callvault.server

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import com.baba.callvault.services.recording.SharedStatusNotice
import com.baba.callvault.system.diagnostics.HandoverLog
import com.baba.callvault.services.recording.VoipArmState
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.services.recording.VoipRingMemory
import com.baba.callvault.services.recording.VoipTelephonyGate

/** Reads the device into [CallPhase.Signals]: in-process binder reads only, never throws, no spawn, no thread (W5 G04-D2 §2.1). */
internal object CallPhaseReader {

    // READ_PHONE_STATE may be missing: a throwing read is UNREAD, and a known-missing permission is reported separately (r3 M2).
    @SuppressLint("MissingPermission")
    fun signals(context: Context): CallPhase.Signals {
        val granted = context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val now = SystemClock.elapsedRealtime()
        @Suppress("DEPRECATION")
        val telephony = runCatching { context.getSystemService(TelephonyManager::class.java)?.callState }.getOrNull()
        return CallPhase.Signals(
            phonePermissionGranted = granted,
            telephony = when (telephony) {
                null -> CallPhase.TelephonyRead.UNREAD
                TelephonyManager.CALL_STATE_RINGING -> CallPhase.TelephonyRead.RINGING
                TelephonyManager.CALL_STATE_OFFHOOK -> CallPhase.TelephonyRead.OFFHOOK
                else -> CallPhase.TelephonyRead.IDLE
            },
            telecomInCall = runCatching { context.getSystemService(TelecomManager::class.java)?.isInCall }.getOrNull(),
            audio = audioRead(runCatching { context.getSystemService(AudioManager::class.java)?.mode }.getOrNull()),
            voipRecording = VoipRecordingCoordinator.isRecording,
            managedCall = VoipTelephonyGate.managedCallOrNull(context),
            appRinging = VoipRingMemory.anyRinging(now),
            appAnsweredFresh = VoipRingMemory.anyAnsweredFresh(now),
            appCallHeld = VoipArmState.snapshot().phase != VoipArmState.Phase.IDLE,
            // The carrier notice is claimed at the RING too (a Standby notice), so "a claim is held" says nothing about an answer (G04-D2 fix r1).
            // Only the live recording state (Active, set after the line went OFFHOOK and the recorder started) counts.
            recordingNoticeHeld = SharedStatusNotice.live != SharedStatusNotice.Live.NONE,
        )
    }

    fun read(context: Context): CallPhase.Reading = CallPhase.read(signals(context))

    private data class Told(val signals: CallPhase.Signals, val reading: CallPhase.Reading)
    @Volatile private var lastTold: Told? = null

    /**
     * [read], and the decision is told in the always-on log with every input (typed codes and flags only), once per change: a phase read
     * runs on every ring and every keep-alive tick, and the same answer would only repeat. Used by every hand-over phase read.
     */
    fun readLogged(context: Context): CallPhase.Reading {
        val s = signals(context)
        val r = CallPhase.read(s)
        val now = Told(s, r)
        if (now != lastTold) {
            lastTold = now
            runCatching { HandoverLog.recordLine(context, HandoverLog.phaseLine(s, r)) }
        }
        return r
    }

    /** Normal = no call; RINGTONE rings; every other mode (in call, in communication, screening, the redirects) is an answered call. */
    internal fun audioRead(mode: Int?): CallPhase.AudioRead = when (mode) {
        null -> CallPhase.AudioRead.UNREAD
        AudioManager.MODE_NORMAL -> CallPhase.AudioRead.NORMAL
        AudioManager.MODE_RINGTONE -> CallPhase.AudioRead.RINGTONE
        else -> CallPhase.AudioRead.CALL
    }
}
