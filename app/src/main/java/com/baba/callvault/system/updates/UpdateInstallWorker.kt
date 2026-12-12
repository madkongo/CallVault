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
    private val downloadCancel = DownloadCancel(networkAllowed = {
        // The constraint held when the job started; this holds it for every attempt after (Wi-Fi gone, mobile data in its place).
        UpdateDownloadNetwork.fromWork(inputData.getString(KEY_NETWORK)).allows(UpdateNetworkChoice.read(applicationContext))
    })

    override suspend fun doWork(): Result = downloadCancel.whileBlocking {
        // The tap's consent (W3-G17 14.2): a job that starts in time keeps it through its own reruns (a pause, a slow link) and uses it
        // up when it really finishes ([UpdateInstallConsent.settle]); a job that starts late is download-only. It is judged at the
        // moment the job would install, by tag, boot and age.
        val consent = UpdateInstallConsent.begin(applicationContext)

        val release = UpdateManager.checkForUpdate(applicationContext, reconcile = false)
        if (release == null) {
            UpdateInstallConsent.clear(applicationContext)
            return@whileBlocking Result.success()
        }
        // User-tapped install: reopen the UI on the new version when it lands.
        val outcome = UpdateManager.downloadAndInstall(
            applicationContext, release, allowInteractiveFallback = true,
            cancel = downloadCancel,
            onProgress = { percent ->
                // Publish to WorkManager so the Home banner can show the download percentage.
                setProgressAsync(workDataOf(KEY_PROGRESS to percent))
            },
            consent = { tag -> UpdateInstallConsent.decideNow(applicationContext, consent, tag) }
        )
        UpdateInstallConsent.settle(applicationContext, outcome)
        // Stopped, paused because the network no longer fits the choice, or an older download still holding the file: not a failure, and
        // not done. WorkManager runs it again after its linear back-off (when the system itself stopped the job, this result is ignored
        // and its own reschedule applies).
        if (outcome.retriesLater) Result.retry() else Result.success()
    }

    companion object {
        /** Whether the Home banner shows "installing": only while an install job is still queued or running (C3). */
        fun isBannerBusy(states: List<androidx.work.WorkInfo.State>): Boolean = states.any { !it.isFinished }

        /** WorkManager progress key: download percentage (0-100). */
        const val KEY_PROGRESS = "progress_percent"

        /** Input data key: the [UpdateDownloadNetwork] the tap chose. */
        const val KEY_NETWORK = "update_network"
    }
}
