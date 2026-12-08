/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** BabApps #538 (design 2026-12-08 section 6.1): the pure part of the locked-boot notice. */
class LockedBootDecisionTest {
    private class Spy(var unlockedAtSecondRead: Boolean = false) {
        var posts = 0
        var withdrawals = 0
        var reads = 0
        fun run(unlockedBefore: Boolean): LockedBootMirror.Outcome = LockedBootDecision.run(
            isUnlocked = { reads++; if (reads == 1) unlockedBefore else unlockedAtSecondRead },
            post = { posts++; LockedBootMirror.Outcome.POSTED },
            withdraw = { withdrawals++ },
        )
    }

    @Test fun `posts nothing when the user is already unlocked`() {
        val spy = Spy()
        assertEquals(LockedBootMirror.Outcome.SKIPPED_ALREADY_UNLOCKED, spy.run(unlockedBefore = true))
        assertEquals(0, spy.posts)
        assertEquals("the second read is not needed", 1, spy.reads)
    }

    @Test fun `withdraws its own post when the unlock came between check and post`() {
        val spy = Spy(unlockedAtSecondRead = true)
        assertEquals(LockedBootMirror.Outcome.POSTED_THEN_WITHDRAWN, spy.run(unlockedBefore = false))
        assertEquals(1, spy.posts)
        assertEquals(1, spy.withdrawals)
    }

    @Test fun `posts when locked before and after`() {
        val spy = Spy(unlockedAtSecondRead = false)
        assertEquals(LockedBootMirror.Outcome.POSTED, spy.run(unlockedBefore = false))
        assertEquals(0, spy.withdrawals)
    }

    @Test fun `a post that did not happen is never withdrawn or read again`() {
        var reads = 0
        var withdrawn = false
        val outcome = LockedBootDecision.run(isUnlocked = { reads++; false }, post = { LockedBootMirror.Outcome.NOTIFICATIONS_OFF }, withdraw = { withdrawn = true })
        assertEquals(LockedBootMirror.Outcome.NOTIFICATIONS_OFF, outcome)
        assertFalse(withdrawn)
        assertEquals(1, reads)
    }

    @Test fun `an unreadable unlock state counts as locked, the case the notice was built for`() {
        val outcome = LockedBootDecision.run(isUnlocked = { throw IllegalStateException() }, post = { LockedBootMirror.Outcome.POSTED }, withdraw = {})
        assertEquals(LockedBootMirror.Outcome.POSTED, outcome)
    }
}
