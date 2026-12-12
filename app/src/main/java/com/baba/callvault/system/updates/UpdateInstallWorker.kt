/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf

/**
 * The user-initiated install (Home banner "Update"). Runs in WorkManager rather than a ViewModel
 * scope so the 80+ MB download and install SURVIVE the user navigating away or a config change —
 * the outcome is reported through the updater's notifications, and the Home banner spinner is driven
 * by this work's observable state.
 *
 * [UpdateManager.checkForUpdate] is called with reconcile=false: the user is actively retrying, so a
 * stale failure from a previous attempt must not surface a scary notification mid-retry.
 */
class UpdateInstallWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    /**
     * #563: the stop signal for the blocking download. WorkManager stops this job (Wi-Fi lost, constraints) by cancelling the coroutine,
     * but a coroutine cancel never reaches a `read()` that is blocked in HttpURLConnection; [DownloadCancel] drops the connection, so
     * the old download ends and cannot write beside the rerun, nor report a failure for a job that was stopped.
     */
    private val downloadCancel = DownloadCancel()

    override suspend fun doWork(): Result = downloadCancel.whileBlocking {
        // The tap's consent (W3-G17 14.2): read and cleared FIRST, so a WorkManager re-run of this job finds none. It is judged later,
        // by tag, boot and age, at the moment the job would install: a late or re-run job downloads, and the user's next tap installs.
        val consent = UpdateInstallConsent.take(applicationContext)

        val release = UpdateManager.checkForUpdate(applicationContext, reconcile = false)
            ?: return@whileBlocking Result.success()
        // User-tapped install: reopen the UI on the new version when it lands.
        UpdateManager.downloadAndInstall(
            applicationContext, release, allowInteractiveFallback = true,
            cancel = downloadCancel,
            onProgress = { percent ->
                // Publish to WorkManager so the Home banner can show the download percentage.
                setProgressAsync(workDataOf(KEY_PROGRESS to percent))
            },
            consent = { tag -> UpdateInstallConsent.decideNow(applicationContext, consent, tag) }
        )
        Result.success()
    }

    companion object {
        /** Whether the Home banner shows "installing": only while an install job is still queued or running (C3). */
        fun isBannerBusy(states: List<androidx.work.WorkInfo.State>): Boolean = states.any { !it.isFinished }

        /** WorkManager progress key: download percentage (0-100). */
        const val KEY_PROGRESS = "progress_percent"
    }
}
