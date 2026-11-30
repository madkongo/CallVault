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
import com.baba.callvault.utils.AppLogger
import java.io.File

/**
 * Orchestrates the in-app update flow shared by the periodic worker and the Home banner:
 *
 * - [checkForUpdate]: cheap JSON query; records an available tag and (manual mode) notifies once.
 * - [downloadAndInstall]: download → verify (pinned cert) → install, silently (auto mode, via the
 *   privileged shell) or interactively (PackageInstaller). The 80+ MB APK is never auto-downloaded
 *   on a metered connection — auto mode defers to the "update available" notification there.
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
     * @return the newer release when one exists, else null.
     */
    fun checkForUpdate(context: Context, reconcile: Boolean = true): GitHubReleases.ReleaseInfo? {
        val preferences = AppPreferences(context)
        if (reconcile) reconcilePendingState(context, preferences)

        val release = GitHubReleases.fetchLatestRelease(preferences.getUpdateSourceOverrideUrl(), ReleaseEtagCache(context)) ?: return null
        if (!UpdateVersion.isNewer(release.tag, BuildConfig.VERSION_NAME)) {
            // Up to date (or ahead, e.g. a local test build): clear any stale banner state.
            preferences.setAvailableUpdateTag(null)
            return null
        }

        AppLogger.i(TAG, "Update available: ${release.tag} (installed ${BuildConfig.VERSION_NAME})")
        preferences.setAvailableUpdateTag(release.tag)
        return release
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
     * @return true when an install was dispatched (final outcome arrives via notifications).
     */
    fun downloadAndInstall(
        context: Context,
        release: GitHubReleases.ReleaseInfo,
        allowInteractiveFallback: Boolean,
        onProgress: (Int) -> Unit = {}
    ): Boolean {
        val preferences = AppPreferences(context)
        val apk = downloadFile(context, release.tag)
        // A resumable partial persists across attempts, but only for THIS release — clear others.
        pruneStalePartials(context, keep = apk)

        // Ongoing progress notification (feedback survives the app's UI being torn down by install).
        val downloaded = GitHubReleases.downloadApk(release, apk) { percent ->
            UpdateNotifications.showDownloadProgress(context, percent)
            onProgress(percent)
        }
        if (!downloaded) {
            UpdateNotifications.cancelProgress(context)
            if (allowInteractiveFallback) {
                UpdateNotifications.showUpdateFailure(
                    context, context.getString(R.string.update_notif_failure_download_text)
                )
            }
            return false
        }
        if (!ApkVerifier.isValidUpdate(context, apk)) {
            cleanupDownloadCache(context)
            UpdateNotifications.showUpdateFailure(
                context, context.getString(R.string.update_notif_failure_verify_text)
            )
            return false
        }

        // #116 (a): built-in mode, no Wi-Fi now and no armed off-Wi-Fi listener: the recorder could not come back after the install.
        // The second tap on the same release goes ahead. Asked before anything is shown or marked, so a hold leaves no half state.
        if (OffWifiUpdateHold.evaluate(context, release.tag) == OffWifiUpdateHold.Verdict.HOLD) {
            AppLogger.i(TAG, "Update install held: no Wi-Fi and no armed off-Wi-Fi listener")
            UpdateNotifications.cancelProgress(context)
            UpdateNotifications.showUpdateHeldOffWifi(context, release.tag)
            return false
        }
        UpdateNotifications.showInstalling(context)
        preferences.setPendingUpdateTag(release.tag)
        return when (UpdateInstaller.installSilentlyViaShell(context, apk)) {
            UpdateInstaller.ShellResult.DISPATCHED -> true
            UpdateInstaller.ShellResult.FAILED -> {
                preferences.setPendingUpdateTag(null)
                UpdateNotifications.showUpdateFailure(
                    context, context.getString(R.string.update_notif_failure_install_text)
                )
                false
            }
            // A call is in progress. Do NOT fall back to the interactive installer — that would kill
            // the app mid-recording just as surely. Clear the pending tag and leave the "update
            // available" notification standing so the user (or the next scheduled check) can install
            // once the call is over.
            UpdateInstaller.ShellResult.DEFERRED_CALL_IN_PROGRESS -> {
                preferences.setPendingUpdateTag(null)
                AppLogger.i(TAG, "Update install deferred: a call is in progress")
                UpdateNotifications.cancelProgress(context)
                // C3: the update is downloaded and ready; one "ready" notice follows the call. No automatic install.
                UpdateReadyNotice.forContext(context).noteDeferred()
                false
            }
            UpdateInstaller.ShellResult.UNAVAILABLE -> {
                if (allowInteractiveFallback && UpdateInstaller.installViaPackageInstaller(context, apk)) {
                    true
                } else {
                    preferences.setPendingUpdateTag(null)
                    // No shell and no interactive path: leave the "update available" notification so
                    // the user can still install manually.
                    notifyAvailableOnce(context, preferences, release.tag)
                    // The system installer is also called off when a call began meanwhile (C3).
                    if (!CallInProgressGate.mayInstall(context)) UpdateReadyNotice.forContext(context).noteDeferred()
                    false
                }
            }
        }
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
