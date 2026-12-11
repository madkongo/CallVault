/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.DriveCopier
import com.baba.callvault.system.storage.DriveCopyClient
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.TimeUnit

/**
 * Runs the Drive presence pass ([DrivePresencePass]) as unique work `cv_drive_presence` (KEEP, NOT_ROAMING), off Home's list path
 * (G16 §3.1, N2-127, #373, BabApps #446). A list load enqueues it through [enqueueIfDue] (the 6 h `checked_at` and the 1 h
 * `attempted_at` floor), a pull-to-refresh through [enqueueNow] (no stamp, but the pass's own cap, network rule and back-off), and the
 * retention sweep through [enqueueIfDue]. A copier that dies or does not start is retried, linear 30 min, at most [MAX_RETRIES] times
 * (30/60/90 min); after that the run ends and the next list load enqueues again.
 */
class DrivePresenceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val pass = DrivePresencePass(
            ctx,
            openCopier = { copierFactory?.invoke(ctx) ?: DriveCopyClient(ctx, honorStop = false) },
            network = { networkProbe?.invoke(ctx) ?: DrivePresencePass.Network.read(ctx) },
        )
        val report = try {
            pass.run(isStopped = { isStopped })
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // attempted_at is already written, so a pass that keeps throwing costs at most one an hour from list loads.
            UsbDebuggingEvents.record(ctx, SafeLine.of(LibraryLines.DRIVE_PRESENCE_FAILED, Arg.cls(e)))
            return Result.success()
        }
        if (report.stop != DrivePresencePass.Stop.COPIER_FAILED) return Result.success()
        val again = runAttemptCount < MAX_RETRIES
        val retryRun = runAttemptCount + 1
        val retryMinutes = (RETRY_MINUTES * retryRun).toInt()
        val copierLine: SafeLine = if (again) {
            SafeLine.of(LibraryLines.DRIVE_PRESENCE_COPIER_RETRY, Arg.count(retryRun), Arg.count(MAX_RETRIES), Arg.count(retryMinutes))
        } else {
            SafeLine.of(LibraryLines.DRIVE_PRESENCE_COPIER_NO_RETRY)
        }
        UsbDebuggingEvents.record(ctx, copierLine)
        return if (again) Result.retry() else Result.success()
    }

    companion object {
        private const val TAG = "CV:DrivePresence"

        const val WORK_NAME = "cv_drive_presence"

        /** Retries after a dead copier (linear: 30, 60, 90 min). */
        const val MAX_RETRIES = 3
        const val RETRY_MINUTES = 30L

        /** Tests only: stands in for the `:drive` copier. Null (the real [DriveCopyClient]) in the app. */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var copierFactory: ((Context) -> DriveCopier)? = null

        /** Tests only: the network the pass sees. Null (the real reading) in the app. */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var networkProbe: ((Context) -> DrivePresencePass.Network)? = null

        /**
         * A list load (or the retention sweep): enqueues a pass only when one is due by the stamps ([DrivePresenceStamps.isDue]).
         * Reads prefs: call it off the main thread. True when it enqueued.
         */
        fun enqueueIfDue(context: Context, now: Long = System.currentTimeMillis()): Boolean {
            if (!DrivePresenceStamps.isDue(context, now)) return false
            enqueue(context)
            return true
        }

        /**
         * Pull-to-refresh, the user's own request: a pass now, whatever the stamps say, REPLACING one that waits in its retry back-off
         * (round 2, L6). Nothing waits for it; the catalog watch shows its result.
         */
        fun enqueueNow(context: Context) = enqueue(context, replace = true)

        /** KEEP for the automatic triggers (list load, retention); REPLACE only for a pull. */
        private fun enqueue(context: Context, replace: Boolean = false) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<DrivePresenceWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_ROAMING).build())
                    .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_MINUTES, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
            }.onFailure { AppLogger.w(TAG, "Could not queue the Drive presence pass: ${it.javaClass.simpleName}") }
        }
    }
}

/**
 * When the presence pass last ran and where its rotation stands (G16 §3.1, L2). Prefs, not the database: they say only "when to look"
 * and "in what order", so a recreated database just gets an early look (§0b.7). The file and `checked_at` key are the ones the inline
 * check used, so an update keeps the last stamp.
 */
internal object DrivePresenceStamps {
    private const val FILE = "cv_drive_presence"
    private const val KEY_CHECKED_AT = "checked_at"
    private const val KEY_ATTEMPTED_AT = "attempted_at"
    private const val KEY_CURSOR = "cursor"
    private const val KEY_SUMMARY_DAY = "backoff_summary_day"

    /** After a completed pass, the earliest a list load enqueues the next. */
    const val CHECK_EVERY_MS = 6 * 60 * 60_000L

    /** After any pass start (metered, thrown or stopped too), the earliest a list load enqueues the next. */
    const val ATTEMPT_FLOOR_MS = 60 * 60_000L

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun checkedAt(context: Context): Long = prefs(context).getLong(KEY_CHECKED_AT, 0L)
    fun attemptedAt(context: Context): Long = prefs(context).getLong(KEY_ATTEMPTED_AT, 0L)
    fun cursor(context: Context): String? = prefs(context).getString(KEY_CURSOR, null)

    /**
     * Whether a list load may enqueue a pass at [now]: [CHECK_EVERY_MS] since the last completed pass AND [ATTEMPT_FLOOR_MS] since the
     * last start. A stamp in the future (the clock was moved back) has an unknown age and does not hold the pass back.
     */
    fun isDue(context: Context, now: Long): Boolean {
        fun elapsed(stamp: Long) = if (stamp > now) Long.MAX_VALUE else now - stamp
        return elapsed(checkedAt(context)) >= CHECK_EVERY_MS && elapsed(attemptedAt(context)) >= ATTEMPT_FLOOR_MS
    }

    fun recordAttempt(context: Context, at: Long) {
        prefs(context).edit().putLong(KEY_ATTEMPTED_AT, at).commit()
    }

    fun recordChecked(context: Context, at: Long) {
        prefs(context).edit().putLong(KEY_CHECKED_AT, at).commit()
    }

    /** The last name an open was answered for; the next pass starts after it. */
    fun setCursor(context: Context, name: String) {
        prefs(context).edit().putString(KEY_CURSOR, name).apply()
    }

    /** Drops the cursor when its name is no longer catalogued. */
    fun pruneCursor(context: Context, catalogued: Set<String>) {
        val c = cursor(context) ?: return
        if (c !in catalogued) prefs(context).edit().remove(KEY_CURSOR).apply()
    }

    /** True once per [day]: the daily back-off summary is due (keyed by the day, never by a time window). */
    fun takeSummaryDay(context: Context, day: String): Boolean {
        if (prefs(context).getString(KEY_SUMMARY_DAY, null) == day) return false
        prefs(context).edit().putString(KEY_SUMMARY_DAY, day).apply()
        return true
    }

    @androidx.annotation.VisibleForTesting
    fun clearForTest(context: Context) {
        prefs(context).edit().clear().commit()
    }
}
