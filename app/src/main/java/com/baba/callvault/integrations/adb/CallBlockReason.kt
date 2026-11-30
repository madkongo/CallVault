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
 * here, by the screen before it starts AND by [AdbShell] again inside its lock, right before the restart. It covers a recording that
 * is live, a ring or an off-hook call, a VoIP session or an app call's audio mode (both through [CallInProgressGate]), and a
 * recording on the local fallback. A read that FAILS counts as a call: an unreadable state never allows the restart.
 */
object CallBlockReason {

    /** The reason now, or null when nothing is up. Blocking-free reads only; safe on any thread. */
    fun now(context: Context): CallBlock? = decide(
        recordingLive = readOrUnknown { isRecordingLive() },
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

    /** A call is being recorded: the daemon says so, or a recording owns the shared notification (VoIP or carrier). */
    private fun isRecordingLive(): Boolean =
        RecorderConnection.service?.isRecording == true || SharedStatusNotice.isHeldByRecording
}
