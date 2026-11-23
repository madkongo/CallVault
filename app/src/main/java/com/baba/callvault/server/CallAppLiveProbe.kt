/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Whether the call app's own capture is live, read OFF the capture thread (a `dumpsys audio` takes a few hundred ms and
 * the near feeder must never wait for it). [request] starts at most one read, and at most one per [minGapMs]; [latest]
 * is the last answer (null until one finishes, or when it could not be read).
 */
internal class CallAppLiveProbe(
    private val read: () -> Boolean?,
    private val minGapMs: Long = MIN_GAP_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Starts the read on its own named daemon thread (the owner supplies it: the threading guard counts threads per file). */
    private val run: (Runnable) -> Unit,
) {
    private val busy = AtomicBoolean(false)
    @Volatile private var result: Boolean? = null
    @Volatile private var lastStartMs = Long.MIN_VALUE

    fun request() {
        val now = nowMs()
        if (lastStartMs != Long.MIN_VALUE && now - lastStartMs < minGapMs) return
        if (!busy.compareAndSet(false, true)) return
        lastStartMs = now
        runCatching {
            run(Runnable {
                try { result = runCatching(read).getOrNull() } finally { busy.set(false) }
            })
        }.onFailure { busy.set(false) }
    }

    fun latest(): Boolean? = result

    companion object {
        const val MIN_GAP_MS = 2_000L
    }
}
