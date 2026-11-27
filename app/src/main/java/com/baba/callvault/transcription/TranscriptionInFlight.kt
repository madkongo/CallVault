/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import androidx.annotation.VisibleForTesting

/**
 * Which recordings have a run right now: a view over the live [RunToken]s (G10 §2.4, the #271 note).
 *
 * Every live token counts, waiting or decoding, of any kind (summaries and clips included), so a rename is deferred
 * and an attach is refused for any of them. A delete no longer asks this and then aborts the one global run: the
 * cascade interrupts exactly the deleted names' tokens (`TranscriptionControl.cancelFor`).
 */
object TranscriptionInFlight {

    /** One immutable snapshot of the names with a live run. */
    fun names(): Set<String> = EngineRuns.snapshot().mapTo(mutableSetOf()) { it.name }

    /** True when any of [displayNames] has a live run. */
    fun isAmong(displayNames: Collection<String>): Boolean {
        if (displayNames.isEmpty()) return false
        return EngineRuns.snapshot().any { it.name in displayNames }
    }

    /** A recording with a live run, or null; for tests and logs that only need one. */
    val displayName: String? get() = EngineRuns.snapshot().firstOrNull()?.name

    private val testClaims = java.util.concurrent.ConcurrentHashMap<String, RunToken>()

    /** Test seam: stands for a run of [displayName] without starting one. */
    @VisibleForTesting
    fun claim(displayName: String) {
        val token = RunToken(RunKind.TAP, displayName, RunEngine.CLOUD)
        testClaims.put(displayName, token)?.let(EngineRuns::unregister)
        EngineRuns.register(token)
    }

    @VisibleForTesting
    fun release(displayName: String) {
        testClaims.remove(displayName)?.let(EngineRuns::unregister)
    }

    @VisibleForTesting
    fun releaseAll() {
        testClaims.values.forEach(EngineRuns::unregister)
        testClaims.clear()
    }
}
