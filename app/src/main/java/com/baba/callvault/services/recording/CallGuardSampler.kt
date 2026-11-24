/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.LiveCaptureZeroRun

/**
 * Once a second during a carrier call: is the mic muted, and, only while the capture's exact-zero run is long, is the call on
 * hold (BabApps #416). A hold records exact zeros, which is not a lost capture; but asking the shell for the call state costs a
 * `dumpsys` fork, so it is NOT done on a normal call: the hold probe starts once the live zero run reaches [PROBE_FROM_MS],
 * repeats every [PROBE_EVERY_TICKS] ticks while the run lasts, and stops when sound returns. A recorder without the
 * zero-run getter ([LiveCaptureZeroRun.UNSUPPORTED]) is never probed and its call is never judged part silent.
 * An unreadable hold answer is "unknown", never "not held".
 */
class CallGuardSampler(
    private val readZeroRunMs: () -> Long,
    private val isMuted: () -> Boolean,
    private val readHold: () -> Boolean?,
    private val nowMs: () -> Long,
) {

    /** What has been seen so far, as one immutable object (times are elapsed-realtime ms; -1 = never). */
    data class Seen(
        val mutedOrHeldAtMs: Long = -1L,
        val holdUnknownAtMs: Long = -1L,
        val holdKnownNotHeldAtMs: Long = -1L,
        val zeroRunUnsupported: Boolean = false,
    )

    private var tick = 0
    private var lastProbeTick = NEVER
    var seen = Seen()
        private set

    /** Counts of hold reads, for the log and the tests. */
    var holdReads = 0
        private set

    /** One second's sampling; returns what has been seen. */
    fun tick(): Seen {
        var s = seen
        if (runCatching { isMuted() }.getOrDefault(false)) s = s.copy(mutedOrHeldAtMs = nowMs())
        val zero = runCatching { readZeroRunMs() }.getOrDefault(LiveCaptureZeroRun.NONE)
        if (zero == LiveCaptureZeroRun.UNSUPPORTED) {
            s = s.copy(zeroRunUnsupported = true)
        } else if (zero >= PROBE_FROM_MS) {
            if (lastProbeTick == NEVER || tick - lastProbeTick >= PROBE_EVERY_TICKS) {
                lastProbeTick = tick
                holdReads++
                val at = nowMs()
                s = when (runCatching { readHold() }.getOrNull()) {
                    true -> s.copy(mutedOrHeldAtMs = at)
                    false -> s.copy(holdKnownNotHeldAtMs = at)
                    null -> s.copy(holdUnknownAtMs = at)
                }
            }
        } else {
            lastProbeTick = NEVER // the run ended: a new one probes at once
        }
        tick++
        seen = s
        return s
    }

    companion object {
        /** The zero run must be this long before the shell is asked anything. */
        const val PROBE_FROM_MS = 5_000L
        const val PROBE_EVERY_TICKS = 4
        private const val NEVER = -1
    }
}
