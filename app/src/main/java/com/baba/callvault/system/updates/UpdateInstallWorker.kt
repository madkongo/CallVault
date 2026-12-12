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
import com.baba.callvault.R
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines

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
        // A job that may use mobile data holds that yes only for the tap's own window (ten minutes to start, a day once started). After
        // that it spends no mobile data and installs nothing: it ends here with a line, and the banner offers the update again (a fresh yes).
        // A Wi-Fi-only job spends none, so it goes on (download-only once the consent has run out).
        if (UpdateDownloadNetwork.fromWork(inputData.getString(KEY_NETWORK)) == UpdateDownloadNetwork.ANY &&
            UpdateInstallConsent.hasLapsed(applicationContext, consent)
        ) {
            UpdateInstallConsent.clear(applicationContext)
            UpdateCheckFailures(applicationContext).set(0)
            UpdateOfflinePauses(applicationContext).set(0)
            CallEndLog.record(applicationContext, SafeLine.of(SystemLines.UPDATE_DOWNLOAD_MOBILE_CONSENT_ENDED))
            return@whileBlocking Result.success()
        }

        val failures = UpdateCheckFailures(applicationContext)
        val release = when (val check = UpdateManager.checkForUpdateResult(applicationContext, reconcile = false)) {
            is UpdateManager.UpdateCheck.Newer -> check.release
            UpdateManager.UpdateCheck.UpToDate -> {
                // A stopped run (WorkManager's stop landed during the check) decides nothing: the rerun asks again with the consent kept.
                if (downloadCancel.isCancelled) return@whileBlocking Result.retry()
                // The server answered and there is nothing newer to install: the job is done.
                failures.set(0)
                UpdateInstallConsent.clear(applicationContext)
                return@whileBlocking Result.success()
            }
            // The server could not be asked (5xx, a rate limit, a timeout): the tap is not used up. The job tries again.
            is UpdateManager.UpdateCheck.Unreachable -> return@whileBlocking checkFailed(failures, check.cause)
        }
        failures.set(0)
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

    /**
     * A check that could not be made (#563): the job asks WorkManager for another run and keeps the consent, so a download that was at 70%
     * is not dropped by one bad answer. The [MAX_FAILED_CHECKS]th failed check in a row ends the job with a plain notice. The count is
     * kept in [UpdateCheckFailures], since every run is a new worker object, and starts again at 0 after any answer and at a fresh tap.
     */
    private fun checkFailed(failures: UpdateCheckFailures, cause: DownloadCause): Result {
        // A stop that landed during the check is no failed check (the failure may be the stop itself): nothing counted, logged or cleared.
        if (downloadCancel.isCancelled) return Result.retry()
        val failed = failures.get() + 1
        recordCheckFailure(applicationContext, cause, failed)
        if (failed < MAX_FAILED_CHECKS) {
            failures.set(failed)
            return Result.retry()
        }
        failures.set(0)
        UpdateInstallConsent.clear(applicationContext)
        CallEndLog.record(applicationContext, SafeLine.of(SystemLines.UPDATE_CHECK_GAVE_UP, Arg.count(failed)))
        UpdateNotifications.showUpdateFailure(applicationContext, applicationContext.getString(R.string.update_notif_failure_download_text))
        return Result.success()
    }

    companion object {
        /** Failed release checks in a row before the job stops retrying: 5 requests over about 5 minutes (30 + 60 + 90 + 120 s of back-off). */
        const val MAX_FAILED_CHECKS = 5

        /** One always-on line: the HTTP status or the exception class (or the named reason), never an address or a message. */
        internal fun recordCheckFailure(context: Context, cause: DownloadCause, failed: Int) {
            val status = cause.httpStatus
            val error = cause.error
            val reason = cause.reason
            val line = when {
                status != null -> SafeLine.of(SystemLines.UPDATE_CHECK_FAILED_HTTP, Arg.status(status), Arg.count(failed), Arg.count(MAX_FAILED_CHECKS))
                error != null -> SafeLine.of(SystemLines.UPDATE_CHECK_FAILED_ERROR, Arg.cls(error.kotlin), Arg.count(failed), Arg.count(MAX_FAILED_CHECKS))
                reason != null -> SafeLine.of(SystemLines.UPDATE_CHECK_FAILED_REASON, Arg.code(reason), Arg.count(failed), Arg.count(MAX_FAILED_CHECKS))
                else -> SafeLine.of(SystemLines.UPDATE_CHECK_FAILED_UNKNOWN, Arg.count(failed), Arg.count(MAX_FAILED_CHECKS))
            }
            CallEndLog.record(context, line)
        }

        /** Whether the Home banner shows "installing": only while an install job is still queued or running (C3). */
        fun isBannerBusy(states: List<androidx.work.WorkInfo.State>): Boolean = states.any { !it.isFinished }

        /** WorkManager progress key: download percentage (0-100). */
        const val KEY_PROGRESS = "progress_percent"

        /** Input data key: the [UpdateDownloadNetwork] the tap chose. */
        const val KEY_NETWORK = "update_network"
    }
}
