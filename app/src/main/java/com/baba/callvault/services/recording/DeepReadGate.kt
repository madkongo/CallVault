/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallCandidatesAnswer.State

/**
 * How often one call's identity reads may make the recorder fork its dumps (G03-A round 2, A1-2; checklist Q14).
 *
 * AOSP's IAudioService has no `getModeOwnerUid`, so the mode owner (and Telecom) come only from `dumpsys audio` / `dumpsys
 * telecom`, which the recorder runs only for a read that can lead to a skip. A deep read is allowed at most every
 * [MIN_GAP_MS] per call; any other read asks for the reflection pass only (no excluded uids, so the recorder forks
 * nothing) and reuses this call's last deep mode and Telecom result while it is under [MIN_GAP_MS] old: the mode owner
 * does not change within a call. With no such result the mode is NOT_READ, which never allows a skip. So R2 (about 1 s
 * after R1) reuses R1's dump, and a skip-watch forks at most once every 10 s. One instance per call, one thread.
 */
internal class DeepReadGate(private val now: () -> Long) {

    private var lastDeepAt: Long? = null
    private var last: CallCandidatesAnswer.Parsed? = null

    /** Whether the next read may be deep. */
    fun mayReadDeep(): Boolean {
        val at = lastDeepAt ?: return true
        return now() - at >= MIN_GAP_MS
    }

    /** A deep read came back: remember its mode and Telecom parts (only when they were actually read). */
    fun remember(deep: CallCandidatesAnswer.Parsed) {
        lastDeepAt = now()
        last = deep.takeUnless { it.unknown }
    }

    /** A shallow read: its mode and Telecom replaced by the last deep result when under [MIN_GAP_MS] old, else NOT_READ. */
    fun merge(shallow: CallCandidatesAnswer.Parsed): CallCandidatesAnswer.Parsed {
        if (shallow.unknown) return shallow
        val at = lastDeepAt
        val prev = last
        if (at == null || prev == null || now() - at >= MIN_GAP_MS) {
            return shallow.copy(modeState = State.NOT_READ, modeUid = null, telState = State.NOT_READ, telPackages = emptyList())
        }
        return shallow.copy(modeState = prev.modeState, modeUid = prev.modeUid, telState = prev.telState, telPackages = prev.telPackages)
    }

    companion object {
        const val MIN_GAP_MS = 10_000L
    }
}
