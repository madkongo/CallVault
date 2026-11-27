/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

/**
 * Whether a recorder-down alert (4716) is up (design W3-G07 §3.3), so Home never reads Ready under it: with it set, a STARTING
 * recorder is "Recording is down". Set by [RecorderDownAlertRunner] when its alert is due (shown or not: the recorder has been down
 * past the grace either way) and by [com.baba.callvault.system.health.SilentFailureNotifier.warnRecorderDownNow] when it posts;
 * cleared with the alert (the runner's CLEAR, the keep-alive stopping, `clearRecorderUnavailable`). Process-wide and volatile: a
 * new process starts false and the runner sets it again at its next due alert.
 */
object RecorderDownState {
    @Volatile
    var alerted: Boolean = false
}

/** Which surface posted a recorder-down alert (design W3-G07 §3.1); named on its always-on line. */
enum class DownSource { BOOT, BOOT_HELD, SHIZUKU_DIED, SHIZUKU_NO_BIND }
