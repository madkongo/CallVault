/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import com.baba.callvault.BuildConfig
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.io.File

/**
 * Orchestrates the in-app update flow shared by the periodic worker and the Home banner:
 *
 * - [checkForUpdate]: cheap JSON query; records an available tag and (manual mode) notifies once.
 * - [downloadAndInstall]: download → verify (pinned cert) → install, silently (auto mode, via the
 *   privileged shell) or interactively (PackageInstaller). The 80+ MB APK is fetched only for a user's tap, on the network the
 *   user chose (W3-G17 3.2): the tap asks before it spends mobile data, and a download that waits for Wi-Fi is not installed
 *   unless the job starts within the install consent window ([UpdateInstallConsent]).
 * - [reconcilePendingState]: an install that was fired but never landed (version unchanged on the
 *   next run) is reported as a failure exactly once.
 */
object UpdateManager {

    private const val TAG = "CV:UpdateManager"
    private const val DOWNLOAD_DIR = "updates"

    /**
     * Per-release download file inside app-private cache. The tag is in the name so a resumable
     * partial is always matched to its own release — a partial can never be resumed against a
     * different version's bytes. [pruneStalePartials] removes other releases' leftovers.
     */
    private fun downloadFile(context: Context, tag: String): File {
        val safeTag = tag.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(File(context.cacheDir, DOWNLOAD_DIR), "CallVault-$safeTag.apk")
    }

    /**
     * Bytes still to fetch for [tag] of [sizeBytes] (W3-G17 3.2): the advertised size minus what the cached file already holds, 0 when the
     * whole file is there. Null when it cannot be told: no size (0 or a tag written by an older build), a file that cannot be read, or a
     * file longer than the size (the next download starts clean). A null is "ask with the no-size wording", never "nothing left".
     */
    fun bytesStillToFetch(context: Context, tag: String, sizeBytes: Long): Long? = bytesStillToFetch(downloadFile(context, tag), sizeBytes)

    /** What the cache holds of [tag] (null: none advertised): whether all of it, and the percent already there (-1 when it cannot be told). */
    fun onDisk(context: Context, tag: String?, sizeBytes: Long): Pair<Boolean, Int> {
        val remaining = tag?.let { bytesStillToFetch(context, it, sizeBytes) }
        return (remaining == 0L) to UpdateBannerState.onDiskPercent(remaining, sizeBytes)
    }

    internal fun bytesStillToFetch(apk: File, sizeBytes: Long): Long? {
        if (sizeBytes <= 0L) return null
        // A missing file is "nothing cached"; any other failure to size it is unknown (never "nothing left").
        val cached = try {
            java.nio.file.Files.size(apk.toPath())
        } catch (_: java.nio.file.NoSuchFileException) {
            return sizeBytes
        } catch (_: java.io.IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        return if (cached > sizeBytes) null else sizeBytes - cached
    }

    /**
     * Bytes the update cache holds now, whatever release or part (at most one release's file is kept, see [pruneStalePartials]): the
     * job's measure of progress between runs ([UpdateNoProgress]). 0 when the folder is missing or cannot be listed.
     */
    fun downloadedBytes(context: Context): Long = runCatching {
        File(context.cacheDir, DOWNLOAD_DIR).listFiles().orEmpty().sumOf { it.length() }
    }.getOrDefault(0L)

    /** Deletes any partial/complete downloads in the cache other than [keep]. */
    private fun pruneStalePartials(context: Context, keep: File) {
        runCatching {
            File(context.cacheDir, DOWNLOAD_DIR).listFiles()?.forEach { file ->
                if (file != keep) file.delete()
            }
        }
    }

    /** A downloaded update nobody installed is dropped after this long (review R35). */
    private const val STALE_DOWNLOAD_MS = 7 * 24 * 60 * 60_000L

    /**
     * Removes downloads in [dir] that can no longer be wanted: not newer than the [installed] version, or untouched
     * for [STALE_DOWNLOAD_MS]. A file whose name is not ours is left alone. A download in progress is touched all
     * the time, so it is never old. Returns how many files were removed (review R35).
     */
    internal fun pruneStaleDownloads(dir: File, installed: String, now: Long): Int {
        var removed = 0
        dir.listFiles().orEmpty().forEach { file ->
            val tag = Regex("^CallVault-(.+)\\.apk(\\.part)?$").find(file.name)?.groupValues?.get(1) ?: return@forEach
            val notNewer = !UpdateVersion.isNewer(tag, installed)
            val old = now - file.lastModified() > STALE_DOWNLOAD_MS
            if ((notNewer || old) && file.delete()) removed++
        }
        return removed
    }

    /** At app start: frees the cache of an update that was declined or failed (review R35). Never throws. */
    fun pruneStaleDownloads(context: Context) {
        runCatching {
            val removed = pruneStaleDownloads(File(context.cacheDir, DOWNLOAD_DIR), BuildConfig.VERSION_NAME, System.currentTimeMillis())
            if (removed > 0) AppLogger.i(TAG, "Removed $removed stale downloaded update file(s)")
        }.onFailure { AppLogger.w(TAG, "Could not prune downloaded updates: ${it.message}") }
    }

    fun cleanupDownloadCache(context: Context) {
        runCatching { File(context.cacheDir, DOWNLOAD_DIR).deleteRecursively() }
    }

    /**
     * Queries the latest release and updates local state. Blocking network I/O — worker thread only.
     * @param reconcile when true, first reports any earlier install that never landed as a failure.
     *                  The user-initiated (banner) path passes false: it is about to retry, so a
     *                  stale failure from the previous attempt must not pop up mid-retry.
     * @return the newer release when one exists, else null (up to date, or the check could not be made: see [checkForUpdateResult]).
     */
    fun checkForUpdate(context: Context, reconcile: Boolean = true): GitHubReleases.ReleaseInfo? =
        (checkForUpdateResult(context, reconcile) as? UpdateCheck.Newer)?.release

    /** [checkForUpdate] with the three endings told apart (#563): a failed check is not "up to date", and must not clear anything. */
    fun checkForUpdateResult(context: Context, reconcile: Boolean = true): UpdateCheck {
        val preferences = AppPreferences(context)
        if (reconcile) reconcilePendingState(context, preferences)

        val release = when (val latest = GitHubReleases.fetchLatest(preferences.getUpdateSourceOverrideUrl(), ReleaseEtagCache(context))) {
            is GitHubReleases.LatestRelease.Unreachable -> return UpdateCheck.Unreachable(latest.cause)
            GitHubReleases.LatestRelease.NoRelease -> return UpdateCheck.UpToDate
            is GitHubReleases.LatestRelease.Found -> latest.release
        }
        if (!UpdateVersion.isNewer(release.tag, BuildConfig.VERSION_NAME)) {
            // Up to date (or ahead, e.g. a local test build): clear any stale banner state.
            preferences.clearAvailableUpdate()
            return UpdateCheck.UpToDate
        }

        AppLogger.i(TAG, "Update available: ${release.tag} (installed ${BuildConfig.VERSION_NAME})")
        preferences.setAvailableUpdate(release.tag, release.apkSizeBytes)
        return UpdateCheck.Newer(release)
    }

    /** How a check ended (#563): a newer release, nothing newer, or no usable answer. */
    sealed interface UpdateCheck {
        data class Newer(val release: GitHubReleases.ReleaseInfo) : UpdateCheck
        data object UpToDate : UpdateCheck
        data class Unreachable(val cause: DownloadCause) : UpdateCheck
    }


    /** The five things [downloadAndInstall] does that touch the outside, as a seam so every outcome is testable (W3-G17 10). */
    internal interface Steps {
        fun download(release: GitHubReleases.ReleaseInfo, apk: File, onProgress: (Int) -> Unit, cancel: DownloadCancel, onEvent: (DownloadEvent, Int, DownloadCause?) -> Unit): Boolean
        fun verify(context: Context, apk: File): Boolean
        fun offWifiHold(context: Context, tag: String): Boolean
        fun installViaShell(context: Context, apk: File): UpdateInstaller.ShellResult
        fun installViaSession(context: Context, apk: File): UpdateInstaller.SessionResult
        /** A separate reading of the network at give-up: true only when the phone positively reads as having none (unreadable is false). */
        fun isOffline(context: Context): Boolean
    }

    private object RealSteps : Steps {
        override fun download(release: GitHubReleases.ReleaseInfo, apk: File, onProgress: (Int) -> Unit, cancel: DownloadCancel, onEvent: (DownloadEvent, Int, DownloadCause?) -> Unit) =
            GitHubReleases.downloadApk(release, apk, onProgress, cancel, onEvent = onEvent)
        override fun isOffline(context: Context) = UpdateNetworkChoice.read(context) == UpdateNetworkRead.NONE
        override fun verify(context: Context, apk: File) = ApkVerifier.isValidUpdate(context, apk)
        override fun offWifiHold(context: Context, tag: String) =
            OffWifiUpdateHold.evaluate(context, tag) == OffWifiUpdateHold.Verdict.HOLD
        override fun installViaShell(context: Context, apk: File) = UpdateInstaller.installSilentlyViaShell(context, apk)
        override fun installViaSession(context: Context, apk: File) = UpdateInstaller.installViaPackageInstaller(context, apk)
    }

    /**
     * Downloads, verifies, and installs [release]. Blocking — worker thread only.
     *
     * Both paths install through the privileged shell first (silent, no dialog — CallVault's
     * advantage). [allowInteractiveFallback] governs what happens when the shell can't come up:
     * the user-initiated (banner) path falls back to a PackageInstaller session (which may show the
     * system confirm dialog); the unattended auto path instead degrades to the "update available"
     * notification, since there is no user present to answer a dialog.
     *
     * @return how it ended (W3-G17 2.3). The progress notification (4731) is cancelled in one `finally` unless the install was
     *         committed, and every exit but a commit writes one always-on line.
     */
    fun downloadAndInstall(
        context: Context,
        release: GitHubReleases.ReleaseInfo,
        allowInteractiveFallback: Boolean,
        onProgress: (Int) -> Unit = {},
        cancel: DownloadCancel = DownloadCancel(),
        consent: (tag: String) -> UpdateInstallConsent.Verdict = { UpdateInstallConsent.Verdict.INSTALL },
    ): InstallOutcome = downloadAndInstall(context, release, allowInteractiveFallback, onProgress, RealSteps, cancel, consent)

    internal fun downloadAndInstall(
        context: Context,
        release: GitHubReleases.ReleaseInfo,
        allowInteractiveFallback: Boolean,
        onProgress: (Int) -> Unit,
        steps: Steps,
        cancel: DownloadCancel = DownloadCancel(),
        consent: (tag: String) -> UpdateInstallConsent.Verdict = { UpdateInstallConsent.Verdict.INSTALL },
    ): InstallOutcome {
        var outcome = InstallOutcome.FAILED_EXCEPTION
        try {
            outcome = run(context, release, allowInteractiveFallback, onProgress, steps, cancel, consent)
        } catch (e: Exception) {
            AppPreferences(context).setPendingUpdateTag(null)
            if (cancel.isCancelled) {
                // #563: a run that was stopped says nothing of failure; WorkManager reruns it.
                outcome = stopped(context, cancel)
            } else {
                CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_FAILED_THROWN, Arg.cls(e)))
                UpdateNotifications.showUpdateFailure(context, context.getString(R.string.update_notif_failure_install_text))
            }
        } finally {
            if (!outcome.leavesSpinner) UpdateNotifications.cancelProgress(context)
        }
        return outcome
    }

    private fun run(
        context: Context,
        release: GitHubReleases.ReleaseInfo,
        allowInteractiveFallback: Boolean,
        onProgress: (Int) -> Unit,
        steps: Steps,
        cancel: DownloadCancel,
        consent: (tag: String) -> UpdateInstallConsent.Verdict,
    ): InstallOutcome {
        val preferences = AppPreferences(context)
        val apk = downloadFile(context, release.tag)
        var earlierDownloadRunning = false
        // A resumable partial persists across attempts, but only for THIS release — clear others.
        pruneStalePartials(context, keep = apk)

        // Ongoing progress notification (feedback survives the app's UI being torn down by install).
        val downloaded = steps.download(release, apk, { percent ->
            UpdateNotifications.showDownloadProgress(context, percent)
            onProgress(percent)
        }, cancel) { event, attempt, cause ->
            // An older download of this file still holds it: not this run's failure (it has its own line below), so no event line here.
            if (event == DownloadEvent.WRITER_WAIT_TIMEOUT) earlierDownloadRunning = true
            else {
                recordDownloadEvent(context, event, attempt, cause)
            }
        }
        // #563: stopped means stopped, whatever the download returned: no failure notice, no verify, no install. A file that
        // did complete is picked up by the rerun, which finds it whole.
        if (cancel.isCancelled) return stopped(context, cancel)
        if (!downloaded && earlierDownloadRunning) {
            // The older run ends by itself (its socket times out or the system stops it); this run is asked again, and says nothing to the user.
            CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_DOWNLOAD_EARLIER_RUNNING))
            return InstallOutcome.EARLIER_DOWNLOAD_RUNNING
        }
        if (!downloaded && pausedForNoNetwork(context, steps)) {
            // A lift or a tunnel: the phone reads as having NO network when the attempts ran out (a positive reading, not just a failed
            // connect: a blocked download host with the network up is a failure below). Not a failure and nothing to tell the user: the
            // partial is kept, the consent stays, and the job's network constraint holds the rerun until a network is back. The runs in a
            // row that end without a byte more on disk are counted by the worker ([UpdateNoProgress]), so a reading that stays "none"
            // while WorkManager keeps running the job (a VPN or a network without the internet flag) ends with the notice.
            CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_DOWNLOAD_PAUSED_OFFLINE))
            return InstallOutcome.PAUSED_OFFLINE
        }
        if (!downloaded) {
            if (allowInteractiveFallback) {
                UpdateNotifications.showUpdateFailure(
                    context, context.getString(R.string.update_notif_failure_download_text)
                )
            }
            CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_FAILED, Arg.code(FailKind.DOWNLOAD)))
            return InstallOutcome.FAILED_DOWNLOAD
        }
        val verified = steps.verify(context, apk)
        // Stopped while the file was being checked (it can take seconds): the verdict is not acted on, the rerun checks again.
        if (cancel.isCancelled) return stopped(context, cancel)
        if (!verified) {
            cleanupDownloadCache(context)
            UpdateNotifications.showUpdateFailure(
                context, context.getString(R.string.update_notif_failure_verify_text)
            )
            CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_FAILED, Arg.code(FailKind.VERIFY)))
            return InstallOutcome.FAILED_VERIFY
        }

        // W3-G17 14.2: asked HERE, after the bytes are in and checked, so a download that took long, a job that started late or
        // after a reboot, or a release that changed all end download-only. The user's next tap installs at once (nothing to fetch).
        val verdict = consent(release.tag)
        if (cancel.isCancelled) return stopped(context, cancel)
        if (verdict != UpdateInstallConsent.Verdict.INSTALL) {
            CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_DOWNLOAD_ONLY, Arg.code(verdict)))
            UpdateNotifications.showDownloaded(context, release.tag)
            return InstallOutcome.DOWNLOADED_ONLY
        }

        // #116 (a): built-in mode, no Wi-Fi now and no armed off-Wi-Fi listener: the recorder could not come back after the install.
        // The second tap on the same release goes ahead. Asked before anything is shown or marked, so a hold leaves no half state.
        val held = steps.offWifiHold(context, release.tag)
        // The last look before anything is shown or installed (#563): a stopped run starts no install.
        if (cancel.isCancelled) return stopped(context, cancel)
        if (held) {
            AppLogger.i(TAG, "Update install held: no Wi-Fi and no armed off-Wi-Fi listener")
            UpdateNotifications.showUpdateHeldOffWifi(context, release.tag)
            return InstallOutcome.HELD_OFF_WIFI
        }
        UpdateNotifications.showInstalling(context)
        preferences.setPendingUpdateTag(release.tag)
        return when (steps.installViaShell(context, apk)) {
            UpdateInstaller.ShellResult.DISPATCHED -> InstallOutcome.COMMITTED
            UpdateInstaller.ShellResult.FAILED -> installFailed(context, preferences, FailKind.INSTALL_SHELL)
            // A call is in progress. Do NOT fall back to the interactive installer — that would kill
            // the app mid-recording just as surely. Clear the pending tag and leave the "update
            // available" notification standing so the user (or the next scheduled check) can install
            // once the call is over.
            UpdateInstaller.ShellResult.DEFERRED_CALL_IN_PROGRESS -> deferredByCall(context, preferences, InstallPath.SHELL)
            UpdateInstaller.ShellResult.UNAVAILABLE ->
                if (allowInteractiveFallback) sessionInstall(context, preferences, apk, steps)
                else {
                    preferences.setPendingUpdateTag(null)
                    // No shell and no interactive path: leave the "update available" notification so
                    // the user can still install manually.
                    notifyAvailableOnce(context, preferences, release.tag)
                    CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_NO_INSTALLER))
                    InstallOutcome.UNAVAILABLE_NO_FALLBACK
                }
        }
    }

    /**
     * Whether a download that gave up did so because the phone has no network: only a separate, positive reading of "none" says so. The
     * last exception alone does not: a download host that is blocked (Private DNS, an ad blocker, a firewall) fails to resolve or connect
     * while the network is up. A reading that cannot be taken ([UpdateNetworkRead.UNKNOWN], or a throw) is no evidence of an outage
     * either: the failure stands.
     */
    private fun pausedForNoNetwork(context: Context, steps: Steps): Boolean =
        runCatching { steps.isOffline(context) }.getOrDefault(false)

    /** One always-on line for a download recovery or give-up (#563): the event word, the attempt number and, for a give-up, the last HTTP status or exception class; no address, no message. */
    internal fun recordDownloadEvent(context: Context, event: DownloadEvent, attempt: Int, cause: DownloadCause? = null) {
        val status = cause?.httpStatus
        val error = cause?.error
        val line = when {
            event == DownloadEvent.GAVE_UP && status != null -> SafeLine.of(SystemLines.UPDATE_DOWNLOAD_GAVE_UP_HTTP, Arg.count(attempt), Arg.status(status))
            event == DownloadEvent.GAVE_UP && error != null -> SafeLine.of(SystemLines.UPDATE_DOWNLOAD_GAVE_UP_ERROR, Arg.count(attempt), Arg.cls(error.kotlin))
            event == DownloadEvent.GAVE_UP && cause?.reason != null -> SafeLine.of(SystemLines.UPDATE_DOWNLOAD_GAVE_UP_REASON, Arg.count(attempt), Arg.code(cause.reason))
            else -> SafeLine.of(SystemLines.UPDATE_DOWNLOAD_EVENT, Arg.code(event), Arg.count(attempt))
        }
        CallEndLog.record(context, line)
    }

    /** The run was stopped by WorkManager (#563): one always-on line, no notice, no failure; the rerun resumes the partial. */
    private fun stopped(context: Context, cancel: DownloadCancel): InstallOutcome {
        val line = if (cancel.pausedForNetwork) SystemLines.UPDATE_DOWNLOAD_PAUSED_NETWORK else SystemLines.UPDATE_DOWNLOAD_STOPPED
        CallEndLog.record(context, SafeLine.of(line))
        return InstallOutcome.STOPPED
    }

    private fun sessionInstall(context: Context, preferences: AppPreferences, apk: File, steps: Steps): InstallOutcome =
        when (steps.installViaSession(context, apk)) {
            UpdateInstaller.SessionResult.COMMITTED -> InstallOutcome.COMMITTED
            UpdateInstaller.SessionResult.CALLED_OFF_CALL -> deferredByCall(context, preferences, InstallPath.SESSION)
            UpdateInstaller.SessionResult.FAILED -> installFailed(context, preferences, FailKind.INSTALL_SESSION)
        }

    private fun installFailed(context: Context, preferences: AppPreferences, kind: FailKind): InstallOutcome {
        preferences.setPendingUpdateTag(null)
        UpdateNotifications.showUpdateFailure(context, context.getString(R.string.update_notif_failure_install_text))
        CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_FAILED, Arg.code(kind)))
        return InstallOutcome.FAILED_INSTALL
    }

    /** C3: the update is downloaded and ready; one "ready" notice follows the call. No automatic install. */
    private fun deferredByCall(context: Context, preferences: AppPreferences, path: InstallPath): InstallOutcome {
        preferences.setPendingUpdateTag(null)
        CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_HELD_CALL, Arg.code(path)))
        UpdateReadyNotice.forContext(context).noteDeferred()
        return InstallOutcome.DEFERRED_CALL
    }

    /** Posts the "update available" notification at most once per tag. */
    fun notifyAvailableOnce(context: Context, preferences: AppPreferences, tag: String) {
        if (!UpdateNoticePolicy.shouldPost(preferences.getLastNotifiedUpdateTag(), tag, preferences.isUpdateNoticeOwnIdAdopted())) return
        UpdateNotifications.showUpdateAvailable(context, tag)
        preferences.setLastNotifiedUpdateTag(tag)
        preferences.setUpdateNoticeOwnIdAdopted(true)
    }

    /**
     * An install was dispatched earlier but the app is still on the same version — the install
     * failed out-of-band (shell `pm install` rejected, user dismissed the confirm dialog, reboot
     * mid-install). Reports the failure once and clears the flag so the user can retry.
     */
    private fun reconcilePendingState(context: Context, preferences: AppPreferences) {
        val pendingTag = preferences.getPendingUpdateTag() ?: return
        if (UpdateVersion.isNewer(pendingTag, BuildConfig.VERSION_NAME)) {
            AppLogger.w(TAG, "Pending update $pendingTag never landed (still on ${BuildConfig.VERSION_NAME}); reporting failure")
            preferences.setPendingUpdateTag(null)
            UpdateNotifications.showUpdateFailure(
                context, context.getString(R.string.update_notif_failure_install_text)
            )
        }
        // Install SUCCEEDED (running version >= pendingTag): do NOT clear the tag here. The
        // MY_PACKAGE_REPLACED receiver owns the success path (notification + cleanup); clearing it
        // here would race that broadcast and could swallow the "update installed" notification.
    }
}
