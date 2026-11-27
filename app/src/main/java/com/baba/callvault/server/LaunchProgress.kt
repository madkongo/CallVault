/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * W3-G06 §2.6 (#276, NH4): when the standalone launch last crossed a step boundary (connect started/done, revival or arm started/done,
 * shell ready, launch command sent, each 1 s of the binder poll, binder arrived). A loop that is still waiting never stamps.
 *
 * The keep-alive's 45 s bound and a non-call joiner's give-up are applied to the time since the last boundary, not to a total: a
 * healthy-slow launch keeps crossing boundaries and is never cut; a wedge is cut 45 s after its last boundary, as fast as today's
 * total cut a wedged first step. Process-wide (one standalone run at a time, SingleFlight).
 */
object LaunchProgress {

    @Volatile
    var lastStepAtMs: Long = 0L
        private set

    @Volatile
    var lastStep: String = "none"
        private set

    /** Clock for the tests; elapsedRealtime in production. */
    @Volatile
    internal var clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    fun stamp(step: String) {
        lastStep = step
        lastStepAtMs = clock()
    }

    /** Time since the later of [sinceMs] (when the waiter began) and the last boundary. */
    fun quietForMs(sinceMs: Long): Long = clock() - maxOf(sinceMs, lastStepAtMs)

    /** Whether a run quiet for longer than [budgetMs] since [sinceMs] counts as wedged. */
    fun wedged(sinceMs: Long, budgetMs: Long): Boolean = quietForMs(sinceMs) > budgetMs
}
