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
enum class UpdateWait { NONE, WIFI, ROAMING }

object UpdateBannerState {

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
}
