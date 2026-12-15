/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import android.os.Process

/** HandoffReceiver publishes this thread before starting it and joins it on stop. */
internal fun handoffDrainThread(
    requestPriority: (Int) -> Unit = { Process.setThreadPriority(it) },
    supervise: () -> Unit,
): Thread = Thread({
    // Priority is only a hint. Even if denied, supervision must run and close the pipe.
    runCatching { requestPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
    supervise()
}, "cv-handoff-drain").apply { isDaemon = true }
