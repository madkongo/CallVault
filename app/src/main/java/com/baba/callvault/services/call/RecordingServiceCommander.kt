/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.Context
import android.content.Intent
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.services.recording.KeepAliveDownNotice
import com.baba.callvault.services.recording.RecordingForegroundService
import com.baba.callvault.services.recording.RecordingNotificationHelper
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SessionLines

/**
 * Sends the start / standby / stop command to [RecordingForegroundService] without ever throwing into the call
 * path (review N26). See [ForegroundStartGuard] for why Android may refuse.
 */
class RecordingServiceCommander(private val appContext: Context) {

    /**
     * @param extras adds this command's own extras (the STOP's late-number snapshot, #265; the quiet standby, #375).
     * @return false only when Android refused a start (sweep M6); a stop always answers true (its refusal has its own fallback).
     */
    fun send(action: String, metadata: RecordingMetadata? = null, extras: (Intent) -> Unit = {}): Boolean {
        val intent = Intent(appContext, RecordingForegroundService::class.java).apply {
            this.action = action
            if (metadata != null) putExtra(RecordingMetadata.EXTRA_METADATA, metadata)
            extras(this)
        }
        if (action == RecordingForegroundService.ACTION_STOP_RECORDING) {
            stop(action, intent)
            return true
        }
        return start(action, intent)
    }

    private fun start(action: String, intent: Intent): Boolean {
        val startAction = StartAction.of(action)
        when (val outcome = ForegroundStartGuard.attempt { appContext.startForegroundService(intent) }) {
            ForegroundStartGuard.Outcome.Started -> {
                ForegroundStartGuard.clearRefused(appContext)
                return true
            }
            is ForegroundStartGuard.Outcome.Refused -> {
                CallEndLog.decision(appContext, ForegroundStartGuard.describe(startAction, outcome.cause, batteryExempt()))
                ForegroundStartGuard.markRefused(appContext)
                runCatching { RecordingNotificationHelper(appContext).showBatteryExemptionNotification() }
                    // One message per cause (G07 §2.1, M3): 4733 now says it and carries Restart now, so 4741 goes. One cancel, no I/O.
                    .onSuccess { KeepAliveDownNotice.clear(appContext) }
                    .onFailure { CallEndLog.record(appContext, SafeLine.of(SessionLines.START_NOTICE_NOT_POSTED, Arg.cls(it))) }
                return false
            }
        }
    }

    /**
     * When Stopping, startService is used because the service is already running: it only carries a new Intent that
     * triggers cleanup (stopService would give the service very little time to finalise). If that is refused,
     * stopService is the last resort, and the result is logged. A refused stop is not a refused start: no flag, no notice.
     */
    private fun stop(action: String, intent: Intent) {
        val outcome = ForegroundStartGuard.attempt { appContext.startService(intent) }
        if (outcome !is ForegroundStartGuard.Outcome.Refused) return
        val startAction = StartAction.of(action)
        CallEndLog.record(appContext, ForegroundStartGuard.describe(startAction, outcome.cause, batteryExempt()))
        val fallback = ForegroundStartGuard.attempt { appContext.stopService(intent) }
        val fallbackLine = when (fallback) {
            ForegroundStartGuard.Outcome.Started -> SafeLine.of(SessionLines.STOP_FALLBACK_DONE)
            is ForegroundStartGuard.Outcome.Refused -> SafeLine.of(SessionLines.STOP_FALLBACK_REFUSED, Arg.cls(fallback.cause))
        }
        CallEndLog.record(appContext, fallbackLine)
    }

    private fun batteryExempt(): Boolean = runCatching { PermissionChecks.hasBatteryExemption(appContext) }.getOrDefault(false)
}
