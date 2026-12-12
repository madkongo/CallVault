/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

/**
 * How [UpdateManager.downloadAndInstall] ended (W3-G17 2.3, N2-098). One value for every exit, so the spinner (notification 4731)
 * is cleared by exactly one rule: [COMMITTED] leaves it (the install is under way; the confirm receiver and the replace
 * receiver own it from then on), every other outcome cancels it.
 */
enum class InstallOutcome {
    /** The shell install was dispatched, or the session was committed. */
    COMMITTED,
    /** A call is up: nothing was installed, the ready notice follows the call. */
    DEFERRED_CALL,
    /** Built-in mode, no Wi-Fi and no armed off-Wi-Fi listener: held with a notice (#116). */
    HELD_OFF_WIFI,
    /** Downloaded and checked, but the tap's consent no longer holds (W3-G17 14.2): "downloaded, tap to install" is posted. */
    DOWNLOADED_ONLY,
    /** The job was stopped by the system (Wi-Fi lost, constraints, quota; #563): nothing is reported, WorkManager reruns it. */
    STOPPED,
    /** An older download of the same file is still running (#563): this run wrote nothing and says nothing; WorkManager reruns it. */
    EARLIER_DOWNLOAD_RUNNING,
    /** The download gave up while the phone had no network (a lift, a tunnel): paused, not failed; WorkManager reruns it when a network is back. */
    PAUSED_OFFLINE,
    FAILED_DOWNLOAD,
    FAILED_VERIFY,
    FAILED_INSTALL,
    /** No shell, and the interactive fallback is not allowed (the unattended path). */
    UNAVAILABLE_NO_FALLBACK,
    /** Anything thrown out of the body. */
    FAILED_EXCEPTION;

    /** The spinner stays only while the install is under way. */
    val leavesSpinner: Boolean get() = this == COMMITTED

    /** The job is not finished: it asks WorkManager for another run, and the tap's install consent stays for it. */
    val retriesLater: Boolean get() = this == STOPPED || this == EARLIER_DOWNLOAD_RUNNING || this == PAUSED_OFFLINE
}

/** Which install path held or failed, for the always-on line. */
enum class InstallPath { SHELL, SESSION }

/** What gave up, for the always-on line. */
enum class FailKind { DOWNLOAD, VERIFY, INSTALL_SHELL, INSTALL_SESSION }
