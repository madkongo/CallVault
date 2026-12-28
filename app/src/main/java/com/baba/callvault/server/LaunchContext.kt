/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * What ONE standalone bring-up run knows about itself (G06-A, BabApps #436, review M5). It replaces three process-wide
 * statics on [RecorderServerLauncher] (`launchCaller`, `launchedThisRun`, `lastLaunchSparedDaemon`) that every run wrote,
 * so one run's values could be read as another's. [RecorderBackend] makes a fresh one inside each run and hands it to
 * [RecorderServerLauncher.ensureServerRunning]; the run's thread is the only writer.
 *
 * @property caller who asked for this run ([RecorderCaller]), for the always-on log (BabApps #95).
 * @property isCall the caller was a call's bring-up (read on the CALLER's thread, G06-D): a call's bring-up is never diagnosed.
 */
class LaunchContext(val caller: BringUpCaller, val isCall: Boolean = false) {

    /** True once this run really tried to launch the daemon (not when it found it up). */
    @Volatile
    var launchedThisRun: Boolean = false
        internal set

    /**
     * True when this run found a daemon recording the call in progress, left it alone, and its binder had not come back:
     * the caller must record NOTHING more for that call (no local capture beside it).
     */
    @Volatile
    var sparedDaemon: Boolean = false
        internal set

    /** General M1 (G06-B2): the call's STOP ended this run; it is "stopped", never "no binder". */
    @Volatile
    var stoppedByCall: Boolean = false
        internal set

    /** BabApps #496 (E2 r2 M1): the pairing refresh's own stop ended this run's wait for the heavy lock; a call that joined it must run for itself. */
    @Volatile
    var stoppedByRefresh: Boolean = false
        internal set

    /** The last step of this run that failed, for its "finished" line (BabApps #701); NONE when every step worked. Only ever said, never decided on. */
    @Volatile
    var lastFailedStep: LaunchFailedStep = LaunchFailedStep.NONE
        internal set
}

/** Where one launch run last failed (BabApps #701). [KEY_NOT_DELIVERED] is a missing binder whose attempt also never passed the start key. */
enum class LaunchFailedStep { NONE, NOT_CONNECTED, SHELL_NOT_READY, NO_BINDER, KEY_NOT_DELIVERED, SPARED_RECORDER, STOPPED, LOCK_NOT_TAKEN }

/** One finished standalone run: whether a binder is available, and the run's own [LaunchContext]. */
data class LaunchResult(val connected: Boolean, val context: LaunchContext)
