/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.isAfterCallBackupWhileWaiting
import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.system.health.SilentFailureNotifier
import java.util.Calendar

/**
 * The stale notice of the "unmetered Wi-Fi only" setting (G16 §4.1, L5): "Drive backup is waiting for unmetered Wi-Fi: N calls". It is
 * shown only for copies that are DUE now under the user's schedule and blocked by the rule (round 2, H1):
 *  - Immediate: a waiting call is due at once (its after-call copy waits on the constraint), so it counts while no unmetered network
 *    was seen since the oldest waiting call;
 *  - Daily/Weekly: only calls older than the last scheduled sweep time count, and only while no sweep started since that time
 *    (a sweep starts only once its UNMETERED constraint holds, [AppPreferences.getUnmeteredSeenAt]). A call waiting for its scheduled
 *    time is not waiting for Wi-Fi.
 * Held calls (keep-or-delete not answered yet) never count: they wait for the user, not for Wi-Fi. Checked off the main thread when the
 * schedule is applied (app start, Settings, the end of a call), after every Drive copy and sweep run, and when the rule changes (M2).
 */
object DriveWifiWait {

    /** How many waiting calls the notice names, or 0 for no notice. Pure. */
    fun waitingCount(
        wifiOnly: Boolean, target: StorageTarget, mode: SyncScheduleMode, lastScheduledAt: Long?, unmeteredSeenAt: Long,
        rows: List<RecordingEntry>, ownership: FileOwnership, held: Set<String>, now: Long = Long.MAX_VALUE,
    ): Int {
        if (!wifiOnly || target == StorageTarget.LOCAL) return 0
        val waiting = rows.filter {
            it.localUri != null && it.driveUri == null && it.driveGoneAt == null && !RecordingCatalog.isSidecarFile(it.displayName) &&
                CloudCopyPolicy.mayGoToCloud(it.displayName) && ownership.classOf(it.displayName) != Ownership.FOREIGN &&
                !AfterCallPolicy.isHeldFile(it.displayName, held)
        }
        if (mode == SyncScheduleMode.IMMEDIATE) {
            val oldest = waiting.minOfOrNull { it.lastModified } ?: return 0
            return if (unmeteredSeenAt < oldest) waiting.size else 0
        }
        val due = lastScheduledAt ?: return 0
        // A scheduled sweep that WorkManager or the phone delays a little is not "waiting for Wi-Fi" (round 3, R2-L1): only after a
        // grace window past the scheduled time.
        if (now - due < SCHEDULE_GRACE_MS) return 0
        val dueRows = waiting.filter { it.lastModified in 1 until due }
        return if (dueRows.isNotEmpty() && unmeteredSeenAt < due) dueRows.size else 0
    }

    /** The most recent scheduled sweep time at or before [now] for Daily/Weekly ([dayOfWeek] as Calendar.DAY_OF_WEEK); null otherwise. */
    fun lastScheduledAt(mode: SyncScheduleMode, hour: Int, minute: Int, dayOfWeek: Int, now: Long): Long? {
        if (mode == SyncScheduleMode.IMMEDIATE) return null
        val c = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        if (mode == SyncScheduleMode.WEEKLY) {
            val back = (c.get(Calendar.DAY_OF_WEEK) - dayOfWeek + DAYS_PER_WEEK) % DAYS_PER_WEEK
            c.add(Calendar.DAY_OF_YEAR, -back)
            if (c.timeInMillis > now) c.add(Calendar.DAY_OF_YEAR, -DAYS_PER_WEEK)
        } else if (c.timeInMillis > now) {
            c.add(Calendar.DAY_OF_YEAR, -1)
        }
        return c.timeInMillis
    }

    suspend fun check(context: Context, now: Long = System.currentTimeMillis()) {
        val prefs = AppPreferences(context)
        if (!prefs.isDriveWifiOnly()) { SilentFailureNotifier.clearDriveWaitingForWifi(context); return }
        // A superseded 2.5.1 original is never uploaded (G02-E2): it is not waiting for Wi-Fi.
        val rows = RecordingCatalog.allOrNull(context)?.let { com.baba.callvault.data.recordings.SupersededOriginals.withoutOrNull(context, it) { e -> e.displayName } } ?: return
        val ownership = FileOwnership.load(context) ?: return
        val mode = prefs.getSyncScheduleMode()
        val n = waitingCount(
            true, prefs.getStorageTarget(), mode,
            lastScheduledAt(mode, prefs.getSyncTimeHour(), prefs.getSyncTimeMinute(), prefs.getSyncDayOfWeek(), now),
            prefs.getUnmeteredSeenAt(), rows, ownership, AfterCallDecisions.noUploadNamesOrNull(context, prefs.isAfterCallBackupWhileWaiting()) ?: return, now,
        )
        if (n > 0) SilentFailureNotifier.warnDriveWaitingForWifi(context, n) else SilentFailureNotifier.clearDriveWaitingForWifi(context)
    }

    private const val DAYS_PER_WEEK = 7

    /** How long past its scheduled time a Daily/Weekly sweep may be late before the notice counts its calls (R2-L1). */
    const val SCHEDULE_GRACE_MS = 2 * 60 * 60_000L
}
