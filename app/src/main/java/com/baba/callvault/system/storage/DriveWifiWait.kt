/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.health.SilentFailureNotifier

/**
 * The stale notice of the "unmetered Wi-Fi only" setting (G16 §4.1, L5): "Drive backup is waiting for unmetered Wi-Fi: N calls", shown
 * while the setting is on and no unmetered network has been seen since the oldest call still waiting for Drive. "Seen" is the start of
 * a copy worker or sweep, which WorkManager starts only once its UNMETERED constraint is met ([AppPreferences.getUnmeteredSeenAt]).
 * Checked off the main thread when the schedule is (re)applied (app start, Settings, the end of a call).
 */
object DriveWifiWait {

    /** How many waiting calls the notice names, or 0 for no notice. Pure. */
    fun waitingCount(wifiOnly: Boolean, target: StorageTarget, unmeteredSeenAt: Long, rows: List<RecordingEntry>, ownership: FileOwnership): Int {
        if (!wifiOnly || target == StorageTarget.LOCAL) return 0
        val waiting = rows.filter {
            it.localUri != null && it.driveUri == null && it.driveGoneAt == null && !RecordingCatalog.isSidecarFile(it.displayName) &&
                CloudCopyPolicy.mayGoToCloud(it.displayName) && ownership.classOf(it.displayName) != Ownership.FOREIGN
        }
        val oldest = waiting.minOfOrNull { it.lastModified } ?: return 0
        return if (unmeteredSeenAt < oldest) waiting.size else 0
    }

    suspend fun check(context: Context) {
        val prefs = AppPreferences(context)
        if (!prefs.isDriveWifiOnly()) { SilentFailureNotifier.clearDriveWaitingForWifi(context); return }
        // A superseded 2.5.1 original is never uploaded (G02-E2): it is not waiting for Wi-Fi.
        val rows = RecordingCatalog.allOrNull(context)?.let { com.baba.callvault.data.recordings.SupersededOriginals.withoutOrNull(context, it) { e -> e.displayName } } ?: return
        val ownership = FileOwnership.load(context) ?: return
        val n = waitingCount(true, prefs.getStorageTarget(), prefs.getUnmeteredSeenAt(), rows, ownership)
        if (n > 0) SilentFailureNotifier.warnDriveWaitingForWifi(context, n) else SilentFailureNotifier.clearDriveWaitingForWifi(context)
    }
}
