/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.ShizukuBind
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines

/**
 * W3-G06 §5.2 (G06-D, BabApps #367): Shizuku READY, the bind made, and no recorder binder within the wait. The keep-alive's per-minute rebind
 * stays (it arms VoIP); this writes ONE always-on line when [THRESHOLD] binds in a row ended that way, and keeps the count as the fact behind G07's
 * alert ("Shizuku is running but will not start CallVault's recorder on this phone", W3-G06 appendix A).
 *
 * - Counted: [ShizukuBind.BindTimedOut] after a wait of at least [MIN_WAIT_MS] (a shorter wait is not "no binder within 10 s").
 * - Ends the streak: a recorder binder (any path), a bound bind, Shizuku not READY, a refused start.
 * - Ignored (not a bind failure): a spared host, a stop by the call, the lock timing out, a mode change, a stale retire.
 */
object ShizukuNoBinderStreak {
    const val THRESHOLD = 3
    const val MIN_WAIT_MS = 10_000L

    private var count = 0
    private var said = false

    /** The streak after [bind]'s outcome; the line when it just reached [THRESHOLD]. */
    @Synchronized
    fun onBindOutcome(bind: ShizukuBind, bindWaitMs: Long): SafeLine? {
        when (bind) {
            ShizukuBind.BindTimedOut -> {
                if (bindWaitMs < MIN_WAIT_MS) return null
                count++
                if (count < THRESHOLD || said) return null
                said = true
                return SafeLine.of(KeepAliveLines.NB_STREAK, Arg.count(count), Arg.ms(MIN_WAIT_MS))
            }
            ShizukuBind.ReadyBound, ShizukuBind.StartFailed, is ShizukuBind.NotReady -> end()
            else -> Unit
        }
        return null
    }

    /** A recorder binder arrived by any path: the streak is over. */
    @Synchronized
    fun onBinderArrived() = end()

    /** Binds in a row that found Shizuku READY and got no binder. */
    @Synchronized
    fun count(): Int = count

    /** True once [THRESHOLD] was reached and not ended since: the fact G07's alert reads. */
    @Synchronized
    fun isStreak(): Boolean = count >= THRESHOLD

    /** The mode changed (see `ShizukuCounters.resetForModeChange`) or a test starts again. */
    @Synchronized
    fun reset() = end()

    private fun end() {
        count = 0
        said = false
    }
}
