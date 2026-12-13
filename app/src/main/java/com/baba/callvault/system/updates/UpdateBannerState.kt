/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import androidx.work.NetworkType
import androidx.work.WorkInfo

/** What the install job is waiting for while it has not started (W3-G17 3.4). */
/** What the job waits for, with the banner text for it ([NONE] has none). [NETWORK]: the phone has no network at all, whatever the job needs. */
enum class UpdateWait(@androidx.annotation.StringRes val textRes: Int) {
    NONE(0),
    WIFI(com.baba.callvault.R.string.home_update_banner_waiting_wifi),
    ROAMING(com.baba.callvault.R.string.home_update_banner_waiting_roaming),
    NETWORK(com.baba.callvault.R.string.home_update_banner_waiting_network),
}

/** What the banner's second line says while a job is unfinished. */
enum class UpdateSubtitle { WAITING, INSTALLING, DOWNLOADING, PREPARING }

object UpdateBannerState {

    /** The string for [subtitle] of a job, or null when it is a download with a percent to show (the caller formats it). Never "0%" for a job with nothing. */
    @androidx.annotation.StringRes
    fun subtitleRes(waiting: UpdateWait, percent: Int): Int? = when (subtitle(waiting, percent)) {
        UpdateSubtitle.WAITING -> waiting.textRes
        UpdateSubtitle.INSTALLING -> com.baba.callvault.R.string.home_update_banner_installing
        UpdateSubtitle.PREPARING -> com.baba.callvault.R.string.update_notif_downloading_title // neutral: nothing is known yet
        UpdateSubtitle.DOWNLOADING -> null
    }

    /** The line for a job that [waiting] on something, or has [percent] done (-1: nothing reported and nothing on disk). */
    fun subtitle(waiting: UpdateWait, percent: Int): UpdateSubtitle = when {
        waiting != UpdateWait.NONE -> UpdateSubtitle.WAITING
        percent >= 100 -> UpdateSubtitle.INSTALLING
        percent < 0 -> UpdateSubtitle.PREPARING
        else -> UpdateSubtitle.DOWNLOADING
    }

    /**
     * Read from the job's own constraint, so the banner says what the job really waits for instead of "Downloading… 0%".
     * Only an ENQUEUED job waits; a running, finished or absent job is [UpdateWait.NONE].
     */
    fun wait(infos: List<WorkInfo>, networkNow: UpdateNetworkRead): UpdateWait {
        val waiting = infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED } ?: return UpdateWait.NONE
        return waitFor(waiting.constraints.requiredNetworkType, waiting.runAttemptCount, networkNow)
    }

    /** The pure rule: [required] is the job's network constraint, [runAttempts] how many runs it has already had. */
    internal fun waitFor(required: NetworkType, runAttempts: Int, networkNow: UpdateNetworkRead): UpdateWait {
        // No network at all is told first: "waiting for Wi-Fi" or "downloading" would both be wrong. An unreadable network is not this.
        if (networkNow == UpdateNetworkRead.NONE) return UpdateWait.NETWORK
        // A job that has already run and is queued again is waiting out its retry delay (it paused itself or was stopped), not necessarily
        // for a network: "waiting for Wi-Fi" while on Wi-Fi would be wrong, and "waiting for a network that is not roaming" is not what
        // it waits for at all. It reads as downloading again, and as waiting for Wi-Fi only while the phone really is not on Wi-Fi.
        if (runAttempts > 0) {
            return if (required == NetworkType.UNMETERED && networkNow != UpdateNetworkRead.UNMETERED) UpdateWait.WIFI else UpdateWait.NONE
        }
        return when (required) {
            NetworkType.UNMETERED -> UpdateWait.WIFI
            NetworkType.NOT_ROAMING -> UpdateWait.ROAMING
            else -> UpdateWait.NONE
        }
    }

    /**
     * The percent the banner shows (#563). The unfinished job's own progress when it has reported one; otherwise, for a job that is
     * queued (a rerun, a pause) and has not reported yet, the share already on disk ([onDiskPercent]); otherwise -1: nothing is known, and
     * [subtitle] then says what the job waits for, or the neutral "Downloading update…", never "Downloading… 0%".
     */
    fun percent(infos: List<WorkInfo>, onDiskPercent: Int): Int {
        val job = infos.firstOrNull { !it.state.isFinished } ?: return -1
        return percentFor(job.progress.getInt(UpdateInstallWorker.KEY_PROGRESS, -1), onDiskPercent)
    }

    internal fun percentFor(progress: Int, onDiskPercent: Int): Int = when {
        progress >= 0 -> progress
        onDiskPercent in 1..100 -> onDiskPercent
        else -> -1
    }

    /** The share of [size] already cached, from [remaining] bytes still to fetch (see [UpdateManager.bytesStillToFetch]); -1 when it cannot be told. */
    fun onDiskPercent(remaining: Long?, size: Long): Int {
        if (remaining == null || size <= 0L) return -1
        return (((size - remaining) * 100L) / size).toInt().coerceIn(0, 100)
    }
}
