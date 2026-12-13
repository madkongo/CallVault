/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.TimeUnit

/**
 * Ensures the daily [UpdateCheckWorker] matches the "check for updates" preference. Mirrors the
 * idempotent [com.baba.callvault.system.storage.RetentionScheduler] pattern; call from
 * Application.onCreate and whenever the preference changes.
 */
object UpdateScheduler {

    private const val TAG = "CV:UpdateScheduler"
    private const val WORK_NAME = "cv_update_check"
    private const val CHECK_NOW_WORK_NAME = "cv_update_check_now"
    // Every 6 h, not 24 (2026-09-29): a user who rarely opens the app still learns of a release the
    // same day. A conditional GitHub GET (If-None-Match; a 304 is free), well inside the 60/h anonymous rate limit.
    private const val PERIOD_HOURS = 6L

    /**
     * Minimum gap between check-on-open triggers, so relaunches can't hammer the GitHub API. 30 min
     * (was 6 h): the point of the on-open check is that opening the app surfaces a release promptly,
     * which a 6 h gate defeated for anyone who had opened it earlier the same day.
     */
    private const val CHECK_ON_OPEN_THROTTLE_MS = 30 * 60 * 1000L

    /** A WorkManager read or change answers from its own database; a longer wait is "unknown" (the caller logs FAILED). */
    private const val WORK_CALL_TIMEOUT_S = 10L

    /** Unique name of the user-initiated install work; the Home banner observes its state. */
    const val INSTALL_WORK_NAME = "cv_update_install"

    /** The first retry of an install job comes after this long; each further one adds as much again (linear). */
    const val INSTALL_BACKOFF_SECONDS = 30L

    fun apply(context: Context) {
        val workManager = WorkManager.getInstance(context)
        if (!AppPreferences(context).isUpdateCheckEnabled()) {
            workManager.cancelUniqueWork(WORK_NAME)
            AppLogger.d(TAG, "Update checks disabled; periodic work cancelled")
            return
        }
        val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(PERIOD_HOURS, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_ROAMING).build()
            )
            .build()
        // UPDATE, not KEEP: an install already carrying the old 24 h schedule must pick up the 6 h one,
        // rather than keep the stale period for the life of the install. Matches the other schedulers.
        workManager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /**
     * Runs an immediate one-time check when the app is opened, so a new release surfaces promptly
     * instead of waiting up to [PERIOD_HOURS] for the daily worker. Throttled by
     * [CHECK_ON_OPEN_THROTTLE_MS] (via the last-check timestamp) so frequent relaunches don't spam
     * the GitHub API. No-op when checks are disabled.
     */
    fun checkNowIfDue(context: Context) {
        val preferences = AppPreferences(context)
        if (!preferences.isUpdateCheckEnabled()) return
        val elapsed = System.currentTimeMillis() - preferences.getLastUpdateCheckMillis()
        if (elapsed < CHECK_ON_OPEN_THROTTLE_MS) return

        val request = OneTimeWorkRequestBuilder<UpdateCheckWorker>()
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_ROAMING).build()
            )
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(CHECK_NOW_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * A check the user asked for by a tap (G17-C, the "newer data" card): [checkNowIfDue] without its throttle. The worker still
     * honours the user's "check for updates" switch (the card does not offer this when it is off). Same unique work, so repeated
     * taps do not stack. An update found is told by the existing "update available" notice (once per release).
     */
    fun checkNowByTap(context: Context) {
        val request = OneTimeWorkRequestBuilder<UpdateCheckWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_ROAMING).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(CHECK_NOW_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * Enqueues the one-time user-initiated install (Home banner "Update"). Unique + KEEP so repeated taps don't stack. [network]
     * is what the user chose (W3-G17 3.2): [UpdateDownloadNetwork.WIFI_ONLY] waits for an unmetered network, [UpdateDownloadNetwork.ANY]
     * may use mobile data but never while roaming (R25). Runs in WorkManager so it outlives the UI.
     */
    fun enqueueInstallNow(context: Context, network: UpdateDownloadNetwork) {
        WorkManager.getInstance(context)
            .enqueueUniqueWork(INSTALL_WORK_NAME, ExistingWorkPolicy.KEEP, installRequest(network))
    }

    /**
     * The install job for [network]. The network is written into its input data every time, so a job replaced by "Use mobile data"
     * is [UpdateDownloadNetwork.ANY] because it says so, not because a key is missing. A retry (a pause, an older download still running)
     * comes after 30 s, then 60 s, 90 s and so on, never the 5 hours an exponential back-off reaches.
     */
    internal fun installRequest(network: UpdateDownloadNetwork, id: java.util.UUID? = null): OneTimeWorkRequest {
        val builder = OneTimeWorkRequestBuilder<UpdateInstallWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network.networkType).build())
            .setInputData(androidx.work.workDataOf(UpdateInstallWorker.KEY_NETWORK to network.name))
            .setBackoffCriteria(BackoffPolicy.LINEAR, INSTALL_BACKOFF_SECONDS, TimeUnit.SECONDS)
        if (id != null) builder.setId(id)
        return builder.build()
    }

    /**
     * "Use mobile data" on the waiting banner (W3-G17 3.4): the job that waits for an unmetered network is replaced by a fresh one that
     * may use mobile data ([ExistingWorkPolicy.REPLACE] on the same unique name, so the banner, which watches by that name, follows it).
     * A fresh request, not an in-place change: a changed job keeps WorkManager's run count and enqueue time, so after many retries its
     * next start lay past the ten-minute window of the tap's consent and the tap was judged expired and lost (#563). A fresh job starts at once.
     * Blocking: call off the main thread.
     *
     * The tap is a fresh consent for [tag], granted BEFORE the replacement (it also starts the failed-check and no-progress counts again),
     * so a job that starts at once sees it, and dropped again when the replacement was not made, so no stale consent is left. A job that
     * started in the moment between the read and the replacement is stopped and starts again from the partial file (the consent of a job that
     * had started is not shortened: [UpdateInstallConsent.grant]).
     */
    fun useMobileDataForWaitingInstall(context: Context, tag: String): UseMobileResult {
        val manager = WorkManager.getInstance(context)
        val infos = runCatching { manager.getWorkInfosForUniqueWork(INSTALL_WORK_NAME).get(WORK_CALL_TIMEOUT_S, TimeUnit.SECONDS) }
            .getOrNull() ?: return UseMobileResult.FAILED
        if (infos.none { it.state == WorkInfo.State.ENQUEUED }) return UseMobileResult.NOT_WAITING
        val freshConsent = UpdateInstallConsent.grant(context, tag)
        val replaced = runCatching {
            manager.enqueueUniqueWork(INSTALL_WORK_NAME, ExistingWorkPolicy.REPLACE, installRequest(UpdateDownloadNetwork.ANY))
                .result.get(WORK_CALL_TIMEOUT_S, TimeUnit.SECONDS)
        }.isSuccess
        if (replaced) return UseMobileResult.CHANGED
        // Only a record this tap wrote is dropped: the consent of a job that had already started is not ours to clear.
        if (freshConsent) UpdateInstallConsent.clear(context)
        return UseMobileResult.FAILED
    }
}

/** How "Use mobile data" ended, for the always-on line. */
enum class UseMobileResult { CHANGED, NOT_WAITING, TOO_LATE, FAILED }
