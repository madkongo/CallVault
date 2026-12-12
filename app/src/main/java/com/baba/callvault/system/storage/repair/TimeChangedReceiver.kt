/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.baba.callvault.utils.AppLogger
import java.io.File

/**
 * The clock-change log's only writer (G02-E §3c.3, R3-1). A manifest receiver for `ACTION_TIME_CHANGED`, which is exempt from the
 * implicit-broadcast limits, so it fires even after CallVault was killed. It appends one line and never opens a note.
 * The write is one small append, done off the main thread by [ClockChangeWorker] (clock changes are rare: a user setting the
 * time, a network time correction).
 */
class TimeChangedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_TIME_CHANGED) return
        // Taken now, on both clocks; the boot only if this process already knows it (no provider read on the main thread).
        val data = androidx.work.workDataOf(
            ClockChangeWorker.KEY_ELAPSED to CaptureClock.elapsedMs(),
            ClockChangeWorker.KEY_WALL to System.currentTimeMillis(),
            ClockChangeWorker.KEY_BOOT to (CaptureClock.cachedBootCount() ?: ClockChangeWorker.BOOT_UNKNOWN),
        )
        runCatching {
            androidx.work.WorkManager.getInstance(context.applicationContext)
                .enqueue(androidx.work.OneTimeWorkRequestBuilder<ClockChangeWorker>().setInputData(data).build())
        }.onFailure { AppLogger.w(TAG, "Could not queue the clock-change line: ${it.javaClass.simpleName}") }
    }

    companion object {
        private const val TAG = "CV:ClockChange"

        /** The append; never throws (a failure leaves the [ClockChangeLog.UNKNOWN] marker, so every later wall-clock reading is AMBIGUOUS). */
        fun record(dir: File, elapsedMs: Long, wallMs: Long, bootCount: Int) {
            runCatching { ClockChangeLog.append(dir, ClockChangeLog.Line(elapsedMs, wallMs, bootCount)) }
                .onFailure {
                    AppLogger.w(TAG, "Could not log a clock change: ${it.javaClass.simpleName}")
                    // A lost line must read as "a change is possible", never as "no change" (checklist 1): leave the marker.
                    runCatching { dir.mkdirs(); File(dir, ClockChangeLog.UNKNOWN).createNewFile() }
                }
        }
    }
}

/**
 * Writes the line [TimeChangedReceiver] captured, off the main thread. WorkManager keeps the request across a process death. When the
 * receiver did not know the boot, it is read here, but only while the elapsed clock proves no reboot came in between; otherwise the
 * boot is unknown and the [ClockChangeLog.UNKNOWN] marker is left, so the change still counts.
 */
class ClockChangeWorker(ctx: Context, params: androidx.work.WorkerParameters) : androidx.work.Worker(ctx, params) {
    override fun doWork(): Result {
        val elapsed = inputData.getLong(KEY_ELAPSED, -1L)
        val wall = inputData.getLong(KEY_WALL, -1L)
        val dir = File(applicationContext.filesDir, ClockChangeLog.DIR)
        var boot = inputData.getInt(KEY_BOOT, BOOT_UNKNOWN)
        if (boot == BOOT_UNKNOWN && elapsed >= 0 && CaptureClock.elapsedMs() >= elapsed) boot = CaptureClock.bootCount(applicationContext)
        if (elapsed < 0 || wall < 0 || boot == BOOT_UNKNOWN) {
            runCatching { dir.mkdirs(); File(dir, ClockChangeLog.UNKNOWN).createNewFile() }
            return Result.success()
        }
        TimeChangedReceiver.record(dir, elapsed, wall, boot)
        return Result.success()
    }

    companion object {
        const val KEY_ELAPSED = "elapsed"
        const val KEY_WALL = "wall"
        const val KEY_BOOT = "boot"
        const val BOOT_UNKNOWN = Int.MIN_VALUE
    }
}
