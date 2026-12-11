/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Verdict

/**
 * When the "CallVault can't refresh its pairing" notice is posted (BabApps #496, design E2 §1.8). The warning is layer two: the refresh itself (and
 * the "Stay paired for good" consent) come first. Told in the last day, once per cycle (per pairing time), for a cause the user can fix, and only
 * while the pairing still stands (after the loss the Pair-again card speaks).
 */
internal object PairingNoticePolicy {
    /** Wi-Fi that is merely not there yet is not worth a warning until the last half day. */
    private const val NETWORK_LEAD_MS = 12 * PairingRefreshPolicy.HOUR_MS

    /** The `noticeFor` value that means "the dateless notice was posted". */
    const val UNDATED_TOLD = -1L

    /** No pairing time at all: told once, for a cause the refresh cannot get past, never from a plan that has tried nothing (the caller checks that). */
    fun decideUndated(verdict: Verdict, hopFailed: Boolean, toldFor: Long, limitAssumed: Boolean): Boolean {
        if (limitAssumed || toldFor == UNDATED_TOLD) return false
        return when (verdict) {
            Verdict.GATE, Verdict.NOT_OUR_ON, Verdict.HIDDEN, Verdict.BLOCKED, Verdict.NETWORK -> true
            Verdict.RUN, Verdict.BACKING_OFF -> hopFailed
            else -> false
        }
    }

    fun decide(verdict: Verdict, hopFailed: Boolean, remainingMs: Long, toldFor: Long, last: Long?, limitAssumed: Boolean = false): Boolean {
        // A limit we could not read or prove is not seven days (round 2 M5). A clock we stamped ourselves may carry the notice, worded as a guess (round 3).
        if (limitAssumed) return false
        if (last == null || toldFor == last) return false
        if (remainingMs <= 0L || remainingMs > PairingRefreshPolicy.NOTICE_LEAD_MS) return false
        return when (verdict) {
            Verdict.GATE, Verdict.NOT_OUR_ON, Verdict.HIDDEN, Verdict.BLOCKED, Verdict.HOP_INEFFECTIVE, Verdict.TOO_CLOSE, Verdict.KEEP_PAIRED_FIRST -> true
            Verdict.NETWORK -> remainingMs <= NETWORK_LEAD_MS
            Verdict.RUN, Verdict.BACKING_OFF -> hopFailed
            else -> false
        }
    }
}
