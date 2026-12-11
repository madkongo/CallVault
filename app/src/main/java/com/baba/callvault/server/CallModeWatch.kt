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
 * The block is a short window ([blocks]), not a state. Only a LATCHED call mode counts. A VoIP call that never leaves `MODE_NORMAL` (some apps) never latches, so for it
 * nothing changes. An unreadable mode is "not ended". Sampled at the start of the capture and then by the near
 * feeder at most every [pollMs] while it reads zeros. Single-threaded; the getters may be read from anywhere.
 */
internal class CallModeWatch(
    private val read: () -> Int?,
    private val pollMs: Long = POLL_MS,
    private val backoffMs: Long = BACKOFF_MS,
) {

    private var nextPollMs = Long.MIN_VALUE
    private var seenCallMode = false
    @Volatile var left = false; private set
    @Volatile var leftAtMs = -1L; private set

    /** Reads the mode at most every [pollMs]; after a failed read, not again for [backoffMs]. */
    fun sample(nowMs: Long) {
        if (nextPollMs != Long.MIN_VALUE && nowMs < nextPollMs) return
        val mode = runCatching(read).getOrNull()
        nextPollMs = nowMs + if (mode == null) backoffMs else pollMs
        if (mode == null) return
        if (mode != MODE_NORMAL) {
            seenCallMode = true
            left = false
        } else if (seenCallMode && !left) {
            left = true
            leftAtMs = nowMs
        }
    }

    /**
     * Whether a re-take should be held off now: only for [END_BLOCK_MS] after the mode left call mode (a hang-up is
     * followed by the stop within about 1.5 s). A call that goes on in `MODE_NORMAL` (LINE's hand-back to the pair
     * watch, a Telegram ring dip, a routing flip) gets its dead-mic rescue back after that.
     */
    fun blocks(nowMs: Long): Boolean = left && nowMs - leftAtMs < END_BLOCK_MS

    companion object {
        const val POLL_MS = 500L
        const val BACKOFF_MS = 2_000L
        const val END_BLOCK_MS = 3_000L
        private const val MODE_NORMAL = 0
    }
}
