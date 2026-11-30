/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.LocalFallbackLease
import com.baba.callvault.services.recording.SharedStatusNotice
import com.baba.callvault.system.updates.CallInProgressGate

/**
 * The one answer to "may adbd be restarted right now?" for the off-Wi-Fi listener (design W1-G04 §5, N2-011).
 *
 * Arming (`tcpip:`) and closing (`usb:`) both restart adbd, and a restart ends the call being recorded (C35). Both are asked through
 * here, by the screen before it starts ([now]) AND again inside the lock ([nowInLock], no binder call), right before the restart. It covers a recording that
 * is live, a ring or an off-hook call, a VoIP session or an app call's audio mode (both through [CallInProgressGate]), and a
 * recording on the local fallback. A read that FAILS counts as a call: an unreadable state never allows the restart.
 */
object CallBlockReason {

    /**
     * The reason now, or null when nothing is up. For the Settings screen and the pending-close tick, OUTSIDE [AdbShell]'s lock: it
     * includes one synchronous binder read of the recorder host, so it must not run under `heavyAdbLock`. Use [nowInLock] there.
     */
    fun now(context: Context): CallBlock? = decide(
        recordingLive = readOrUnknown { isRecordingLive(askHost = true) },
        callUp = readOrUnknown { CallInProgressGate.isCallInProgress(context) },
        localFallback = readOrUnknown { LocalFallbackLease.shared.active },
    )

    /**
     * The same answer for use INSIDE `heavyAdbLock` (G04-D r1 finding 1): in-process reads only, no binder call. The recorder launcher
     * serialises on the same lock, so a hung recorder host asked here would stall arming and the launcher that would recover it. A
     * live recording is still seen: it holds the shared notification, and its call is up in the gate (telephony state, VoIP, audio mode).
     */
    fun nowInLock(context: Context): CallBlock? = decide(
        recordingLive = readOrUnknown { isRecordingLive(askHost = false) },
        callUp = readOrUnknown { CallInProgressGate.isCallInProgress(context) },
        localFallback = readOrUnknown { LocalFallbackLease.shared.active },
    )

    /**
     * The pure rule, first match wins. Each read is true, false or null (it threw): null is never "no call".
     * A live recording is named first (the most specific), then a call, then the fallback, then a failed read.
     */
    internal fun decide(recordingLive: Boolean?, callUp: Boolean?, localFallback: Boolean?): CallBlock? = when {
        recordingLive == true -> CallBlock.RECORDING_LIVE
        callUp == true -> CallBlock.CALL_UP
        localFallback == true -> CallBlock.LOCAL_FALLBACK
        recordingLive == null || callUp == null || localFallback == null -> CallBlock.UNREADABLE
        else -> null
    }

    private inline fun readOrUnknown(read: () -> Boolean): Boolean? = runCatching { read() }.getOrNull()

    /**
     * A call is being recorded: a recording owns the shared notification (VoIP or carrier), or, only when [askHost], the daemon says so
     * over a binder call (which can block on a hung host: never under the ADB lock).
     */
    private fun isRecordingLive(askHost: Boolean): Boolean =
        SharedStatusNotice.isHeldByRecording || (askHost && RecorderConnection.service?.isRecording == true)
}
