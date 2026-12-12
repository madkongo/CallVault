/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.system.storage.EmptyDriveCopyPolicy.Swap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An empty Drive document is "unsettled" at first (Q47: Drive reports 0 bytes while an upload settles, and deleting on that
 * signal lost recordings), and only replaced once it is old enough to have settled and is still empty.
 */
class EmptyDriveCopyPolicyTest {

    private val day = 24 * 60 * 60_000L
    private val now = 10 * day

    @Test
    fun `an empty copy just written is left alone`() {
        assertFalse(EmptyDriveCopyPolicy.isStaleEmpty(0L, 5_000L, existingModifiedMs = now - 60_000L, nowMs = now))
    }

    @Test
    fun `an empty copy older than the settle time is stale`() {
        assertTrue(EmptyDriveCopyPolicy.isStaleEmpty(0L, 5_000L, existingModifiedMs = now - day, nowMs = now))
        assertFalse("one millisecond short", EmptyDriveCopyPolicy.isStaleEmpty(0L, 5_000L, existingModifiedMs = now - day + 1, nowMs = now))
    }

    @Test
    fun `the settle time is a full day`() {
        assertEquals(day, EmptyDriveCopyPolicy.SETTLE_MS)
    }

    @Test
    fun `an unknown age is never stale, and neither is a time in the future`() {
        assertFalse(EmptyDriveCopyPolicy.isStaleEmpty(0L, 5_000L, existingModifiedMs = 0L, nowMs = now))
        assertFalse(EmptyDriveCopyPolicy.isStaleEmpty(0L, 5_000L, existingModifiedMs = -1L, nowMs = now))
        assertFalse(EmptyDriveCopyPolicy.isStaleEmpty(0L, 5_000L, existingModifiedMs = now + day, nowMs = now))
    }

    @Test
    fun `only a measured zero is empty, not an unknown or a partial size`() {
        assertFalse("unknown length", EmptyDriveCopyPolicy.isStaleEmpty(-1L, 5_000L, now - 2 * day, now))
        assertFalse("partial copy is the truncated-copy rule's business", EmptyDriveCopyPolicy.isStaleEmpty(100L, 5_000L, now - 2 * day, now))
    }

    @Test
    fun `nothing is replaced when the source size is unknown`() {
        assertFalse(EmptyDriveCopyPolicy.isStaleEmpty(0L, 0L, now - 2 * day, now))
        assertFalse(EmptyDriveCopyPolicy.isStaleEmpty(0L, -1L, now - 2 * day, now))
    }

    @Test
    fun `a staged copy of the full size replaces the empty one`() {
        assertEquals(Swap.PUBLISH, EmptyDriveCopyPolicy.swapDecision(existingSizeNow = 0L, stagedBytes = 5_000L, sourceSize = 5_000L))
        assertEquals("an unreadable length is still empty enough", Swap.PUBLISH, EmptyDriveCopyPolicy.swapDecision(-1L, 5_000L, 5_000L))
    }

    @Test
    fun `an old document that filled in meanwhile is kept and the staged copy dropped`() {
        assertEquals(Swap.KEEP_EXISTING, EmptyDriveCopyPolicy.swapDecision(existingSizeNow = 5_000L, stagedBytes = 5_000L, sourceSize = 5_000L))
    }

    @Test
    fun `a staged copy that is not the full size never replaces anything`() {
        assertEquals(Swap.DISCARD_STAGED, EmptyDriveCopyPolicy.swapDecision(0L, 4_999L, 5_000L))
        assertEquals(Swap.DISCARD_STAGED, EmptyDriveCopyPolicy.swapDecision(0L, 0L, 5_000L))
    }

    @Test
    fun `a whole staged copy left by a failed publish is published, not uploaded again`() {
        assertTrue(EmptyDriveCopyPolicy.canPublishLeftover(stagedSize = 5_000L, sourceSize = 5_000L, finalNameExists = false))
        assertFalse("a final copy exists", EmptyDriveCopyPolicy.canPublishLeftover(5_000L, 5_000L, finalNameExists = true))
        assertFalse("not whole", EmptyDriveCopyPolicy.canPublishLeftover(4_999L, 5_000L, finalNameExists = false))
        assertFalse("unknown source", EmptyDriveCopyPolicy.canPublishLeftover(0L, 0L, finalNameExists = false))
    }
}
