/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import com.baba.callvault.utils.AppLogger

/**
 * The one owner of the capture pipe's write end (review C116).
 *
 * The native drain is always told to keep the pipe open on an abnormal exit, and closes it itself only on a clean stop
 * ([nativeClosedIt]). Every other end, and every exception, closes it here, exactly once: closing the same descriptor
 * number twice can close one that another thread has opened in between.
 */
class HandoffPipeOwner(private val writeFd: Int, private val closeFd: (Int) -> Unit) {
    private var finished = false

    /** Native closed the write end itself (a clean stop); this owner must not close it again. */
    @Synchronized
    fun nativeClosedIt() { finished = true }

    /** Closes the write end unless native already did or this owner already has. Never throws. */
    @Synchronized
    fun close() {
        if (finished) return
        finished = true
        runCatching { closeFd(writeFd) }
            .onFailure { AppLogger.w("CV:HandoffRecv", "closing the capture pipe failed: ${it.message}") }
    }
}
