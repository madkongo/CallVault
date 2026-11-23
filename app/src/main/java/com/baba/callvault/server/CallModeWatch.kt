/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Whether the call audio has ended: the audio mode was a call mode (anything but `MODE_NORMAL`) at some point in this
 * capture and is `MODE_NORMAL` now. At hang-up the call app lets go and the mic reads zeros; re-taking it then (2
 * re-takes at ~11:23:01 on the OnePlus 9 Pro) opens a microphone for a call that is over.
 *
 * Only a LATCHED call mode counts. A VoIP call that never leaves `MODE_NORMAL` (some apps) never latches, so for it
 * nothing changes. An unreadable mode is "not ended". Sampled at the start of the capture and then by the near
 * feeder at most every [pollMs] while it reads zeros. Single-threaded; the getters may be read from anywhere.
 */
internal class CallModeWatch(private val read: () -> Int?, private val pollMs: Long = POLL_MS) {

    private var lastPollMs = Long.MIN_VALUE
    private var seenCallMode = false
    @Volatile var left = false; private set
    @Volatile var leftAtMs = -1L; private set

    fun sample(nowMs: Long) {
        if (lastPollMs != Long.MIN_VALUE && nowMs - lastPollMs < pollMs) return
        lastPollMs = nowMs
        val mode = runCatching(read).getOrNull() ?: return
        if (mode != MODE_NORMAL) {
            seenCallMode = true
            left = false
        } else if (seenCallMode && !left) {
            left = true
            leftAtMs = nowMs
        }
    }

    companion object {
        const val POLL_MS = 100L
        private const val MODE_NORMAL = 0
    }
}
