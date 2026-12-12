/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

/**
 * BabApps #538: the pure order of the locked-boot notice, so the lock-screen notice is shown only while the phone really is locked.
 *
 * Check before the post (an unlocked phone gets nothing), post, check again (an unlock between the two means the main process's own
 * withdrawals may already have run: this post withdraws itself). An unlock after the second check happens after the post, so those
 * withdrawals come later and remove it. An unreadable unlock state counts as locked: the notice is the safe direction there.
 */
internal object LockedBootDecision {
    fun run(isUnlocked: () -> Boolean, post: () -> LockedBootMirror.Outcome, withdraw: () -> Unit): LockedBootMirror.Outcome {
        if (readUnlocked(isUnlocked)) return LockedBootMirror.Outcome.SKIPPED_ALREADY_UNLOCKED
        val outcome = post()
        if (outcome != LockedBootMirror.Outcome.POSTED) return outcome
        if (!readUnlocked(isUnlocked)) return outcome
        withdraw()
        return LockedBootMirror.Outcome.POSTED_THEN_WITHDRAWN
    }

    private fun readUnlocked(isUnlocked: () -> Boolean): Boolean = runCatching(isUnlocked).getOrDefault(false)
}
