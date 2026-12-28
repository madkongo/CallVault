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
        val failures = UpdateCheckFailures(applicationContext)
        val release = when (val check = UpdateManager.checkForUpdateResult(applicationContext, reconcile = false)) {
            is UpdateManager.UpdateCheck.Newer -> check.release
            UpdateManager.UpdateCheck.UpToDate -> {
                // A stopped run (WorkManager's stop landed during the check) decides nothing: the rerun asks again with the consent kept.
                if (downloadCancel.isCancelled) return@whileBlocking retryLater()
                // The server answered and there is nothing newer to install: the job is done.
                resetCounters(failures)
                UpdateInstallConsent.clear(applicationContext)
                return@whileBlocking Result.success()
            }
            // The server could not be asked (5xx, a rate limit, a timeout): the tap is not used up. The job tries again.
            is UpdateManager.UpdateCheck.Unreachable -> return@whileBlocking checkFailed(failures, check.cause)
        }
        keep(failures.set(0), CounterKind.CHECK_FAILURES)
        // A job that may use mobile data holds that yes only for the tap's own window (ten minutes to start, a day once started, the same
        // boot). When it has lapsed and bytes are still to fetch, the job spends no mobile data: it goes on as a Wi-Fi-only download that
        // installs nothing, and the banner offers "Use mobile data" (the fresh yes). A file that is already whole needs no data: it goes the
        // normal way (download-only, with the "downloaded, tap to install" notice). A Wi-Fi-only job spends none, so it goes on as it is.
        if (mobileConsentLapsed(consent, release)) return@whileBlocking continueAsWifiOnlyJob(consent, failures)
        // User-tapped install: reopen the UI on the new version when it lands.
        val onProgress = { percent: Int ->
            // Publish to WorkManager so the Home banner can show the download percentage.
            setProgressAsync(workDataOf(KEY_PROGRESS to percent))
            Unit
        }
        val judge = { tag: String -> UpdateInstallConsent.decideNow(applicationContext, consent, tag) }
        val outcome = Seams.download?.invoke(applicationContext, release, downloadCancel, onProgress, judge)
            ?: UpdateManager.downloadAndInstall(
                applicationContext, release, allowInteractiveFallback = true,
                cancel = downloadCancel, onProgress = onProgress, consent = judge,
            )
        UpdateInstallConsent.settle(applicationContext, outcome)
        // Stopped, paused because the network no longer fits the choice, or an older download still holding the file: not a failure, and
        // not done. WorkManager runs it again after its linear back-off (when the system itself stopped the job, this result is ignored
        // and its own reschedule applies). The runs in a row that add no byte are counted, and the cap ends the job with the notice.
        if (outcome.retriesLater) retryLater() else { keep(UpdateNoProgress(applicationContext).reset(), CounterKind.NO_PROGRESS); Result.success() }
    }

    /** True for a job that may use mobile data, whose yes no longer holds, and that still has bytes to fetch (or cannot tell). */
    private fun mobileConsentLapsed(consent: UpdateInstallConsent.Record?, release: GitHubReleases.ReleaseInfo): Boolean {
        if (UpdateDownloadNetwork.fromWork(inputData.getString(KEY_NETWORK)) != UpdateDownloadNetwork.ANY) return false
        if (!UpdateInstallConsent.hasLapsed(applicationContext, consent, release.tag)) return false
        return UpdateManager.bytesStillToFetch(applicationContext, release.tag, release.apkSizeBytes) != 0L
    }

    /**
     * The lapsed mobile-data job goes on as a Wi-Fi-only job in place (same id) and asks for its next run. Its counters start again (a new
     * job). A job that could not be changed ends here, as it did before: nothing fetched, nothing installed, the banner offers the update.
     */
    private fun continueAsWifiOnlyJob(consent: UpdateInstallConsent.Record?, failures: UpdateCheckFailures): Result {
        val wasUnderWay = consent?.continued == true // a job that began inside its ten minutes and has outlived its day or its boot
        val changed = (Seams.continueWifiOnly ?: { context, id -> continueAsWifiOnly(context, id) })(applicationContext, id)
        if (changed) {
            resetCounters(failures)
            val line = if (wasUnderWay) SystemLines.UPDATE_DOWNLOAD_MOBILE_CONSENT_LAPSED_MID_DOWNLOAD else SystemLines.UPDATE_DOWNLOAD_MOBILE_CONSENT_LAPSED_BEFORE_START
            CallEndLog.record(applicationContext, SafeLine.of(line))
            return Result.retry()
        }
        UpdateInstallConsent.clear(applicationContext)
        resetCounters(failures)
        CallEndLog.record(applicationContext, SafeLine.of(SystemLines.UPDATE_DOWNLOAD_MOBILE_CONSENT_ENDED))
        return Result.success()
    }

    /**
     * A run that ends "try again later" (a stop, an older download still running, a pause for no network, a stop during the check): asks
     * WorkManager for another run, and counts it in [UpdateNoProgress] unless the files on disk grew since the last run. The [UpdateNoProgress.MAX_RUNS]th
     * such run in a row ends the job with the plain notice (the partial is kept, a new tap resumes it).
     */
    private fun retryLater(): Result {
        val progress = UpdateNoProgress(applicationContext)
        val count = progress.count() + 1
        return when (progress.afterRun(UpdateManager.downloadedBytes(applicationContext))) {
            UpdateNoProgress.RunVerdict.RETRY -> Result.retry()
            UpdateNoProgress.RunVerdict.RETRY_UNSAVED -> {
                CallEndLog.record(applicationContext, SafeLine.of(SystemLines.UPDATE_COUNTER_WRITE_FAILED, Arg.code(CounterKind.NO_PROGRESS)))
                Result.retry()
            }
            UpdateNoProgress.RunVerdict.WRITE_FAILED -> {
                CallEndLog.record(applicationContext, SafeLine.of(SystemLines.UPDATE_COUNTER_WRITE_FAILED, Arg.code(CounterKind.NO_PROGRESS)))
                giveUp(progress, count)
            }
            UpdateNoProgress.RunVerdict.GIVE_UP -> giveUp(progress, count)
        }
    }

    /** The one way a job that cannot be bounded or has stalled for a day ends: the counters start again, the consent is used up, one line, one notice. */
    private fun giveUp(progress: UpdateNoProgress, runs: Int): Result {
        keep(progress.reset(), CounterKind.NO_PROGRESS)
        keep(UpdateCheckFailures(applicationContext).set(0), CounterKind.CHECK_FAILURES)
        UpdateInstallConsent.clear(applicationContext)
        CallEndLog.record(applicationContext, SafeLine.of(SystemLines.UPDATE_NO_PROGRESS_GAVE_UP, Arg.count(runs)))
        UpdateNotifications.showUpdateFailure(applicationContext, applicationContext.getString(R.string.update_notif_failure_download_text))
        return Result.success()
    }

    private fun resetCounters(failures: UpdateCheckFailures) {
        keep(failures.set(0), CounterKind.CHECK_FAILURES)
        keep(UpdateNoProgress(applicationContext).reset(), CounterKind.NO_PROGRESS)
    }

    /** A reset whose write was lost leaves an old count: it can only end a job earlier with the notice, never keep one alive. One line says so. */
    private fun keep(written: Boolean, kind: CounterKind) {
        if (!written) CallEndLog.record(applicationContext, SafeLine.of(SystemLines.UPDATE_COUNTER_WRITE_FAILED, Arg.code(kind)))
    }

    /**
     * A check that could not be made (#563): the job asks WorkManager for another run and keeps the consent, so a download that was at 70%
     * is not dropped by one bad answer. The [MAX_FAILED_CHECKS]th failed check in a row ends the job with a plain notice. The count is
     * kept in [UpdateCheckFailures], since every run is a new worker object, and starts again at 0 after any answer and at a fresh tap.
     * The count is written with a commit and its result is checked: a count that cannot be kept ends the job now (it could not be bounded).
     */
    private fun checkFailed(failures: UpdateCheckFailures, cause: DownloadCause): Result {
        // A stop that landed during the check is no failed check (the failure may be the stop itself): it counts as a run without progress.
        if (downloadCancel.isCancelled) return retryLater()
        val failed = failures.get() + 1
        recordCheckFailure(applicationContext, cause, failed)
        if (failed < MAX_FAILED_CHECKS) {
            if (failures.set(failed)) return Result.retry()
            CallEndLog.record(applicationContext, SafeLine.of(SystemLines.UPDATE_COUNTER_WRITE_FAILED, Arg.code(CounterKind.CHECK_FAILURES)))
        }
        keep(failures.set(0), CounterKind.CHECK_FAILURES)
        UpdateInstallConsent.clear(applicationContext)
        CallEndLog.record(applicationContext, SafeLine.of(SystemLines.UPDATE_CHECK_GAVE_UP, Arg.count(failed)))
        UpdateNotifications.showUpdateFailure(applicationContext, applicationContext.getString(R.string.update_notif_failure_download_text))
        return Result.success()
    }

    /**
     * Test seams, null in production: the step that downloads and installs (so a test can say how a run ended), and the change of the
     * waiting job to Wi-Fi only. Reset by the tests that set them.
     */
    internal object Seams {
        @Volatile var download: ((Context, GitHubReleases.ReleaseInfo, DownloadCancel, (Int) -> Unit, (String) -> UpdateInstallConsent.Verdict) -> InstallOutcome)? = null
        @Volatile var continueWifiOnly: ((Context, java.util.UUID) -> Boolean)? = null
    }

    companion object {
        /**
         * Failed release checks in a row before the job stops retrying: 5 requests. The wait after run number r is 30 s * r (WorkManager's own
         * count of every run the job ever had), so the 4 waits between them are 30 * (4 * m + 10) s after m earlier runs: 300 s (about 5
         * minutes) for a fresh job, 6,300 s (1.75 h) for m = 50. (📐 CALCULATED from the back-off, never measured.)
         */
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

        /** How long WorkManager is given to take a change of the job (its own database answers; a longer wait is "not changed"). */
        private const val WORK_CALL_TIMEOUT_S = 10L

        /**
         * The running job [id] goes on as a Wi-Fi-only job (its consent for mobile data ran out): changed in place (same id, so the banner keeps
         * watching it); the change applies to its next run, which the caller asks for with `Result.retry()`. Blocking: the worker's own thread.
         */
        internal fun continueAsWifiOnly(context: Context, id: java.util.UUID): Boolean {
            val request = UpdateScheduler.installRequest(UpdateDownloadNetwork.WIFI_ONLY, id)
            val result = runCatching {
                androidx.work.WorkManager.getInstance(context).updateWork(request).get(WORK_CALL_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)
            }.getOrNull()
            return acceptsContinuation(result)
        }

        /**
         * Whether WorkManager's answer to the change means the job goes on as Wi-Fi only: applied now, or applied to the next run (the job is
         * running, which is the usual case here). Anything else, and no answer in time (an exception or a timeout, [result] null), ends the job.
         */
        internal fun acceptsContinuation(result: androidx.work.WorkManager.UpdateResult?): Boolean =
            result == androidx.work.WorkManager.UpdateResult.APPLIED_IMMEDIATELY ||
                result == androidx.work.WorkManager.UpdateResult.APPLIED_FOR_NEXT_RUN

        /** Whether the Home banner shows "installing": only while an install job is still queued or running (C3). */
        fun isBannerBusy(states: List<androidx.work.WorkInfo.State>): Boolean = states.any { !it.isFinished }

        /** WorkManager progress key: download percentage (0-100). */
        const val KEY_PROGRESS = "progress_percent"

        /** Input data key: the [UpdateDownloadNetwork] the tap chose. */
        const val KEY_NETWORK = "update_network"
    }
}
