/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A F2, design 3.5 r5: the one freeze, its fail-closed read and the window written in the same commit as the filter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DistributionFreezeTest {

    private val unknownIncoming = mapOf<String, Any?>("ignore_contacts_mode_incoming" to 1)

    @Test
    fun `nothing stored is not frozen`() {
        assertFalse(DistributionFreeze.active(emptyMap<String, Any?>()))
    }

    @Test
    fun `an unreadable filter freezes with no window written at all`() {
        assertTrue(DistributionFreeze.active(unknownIncoming))
        assertTrue(DistributionFreeze.active(mapOf("ignore_contacts_mode_outgoing" to "selected", "ignored_contacts_outgoing" to 4)))
        assertTrue(DistributionFreeze.active(mapOf("voip_excluded_packages" to 4)))
    }

    @Test
    fun `an open or unreviewed window freezes and a reviewed one does not`() {
        assertTrue(DistributionFreeze.active(mapOf("freeze_since" to 100L)))
        assertTrue(DistributionFreeze.active(mapOf("freeze_since" to 100L, "freeze_until" to 200L)))
        assertTrue(DistributionFreeze.active(mapOf("freeze_since" to 100L, "freeze_until" to 200L, "freeze_reviewed" to false)))
        assertFalse(DistributionFreeze.active(mapOf("freeze_since" to 100L, "freeze_until" to 200L, "freeze_reviewed" to true)))
    }

    @Test
    fun `a window that cannot be read freezes, fail closed`() {
        assertTrue(DistributionFreeze.active(mapOf("freeze_since" to "yesterday")))
        assertTrue(DistributionFreeze.active(mapOf("freeze_reviewed" to 1)))
        assertTrue(DistributionFreeze.active(mapOf("freeze_since" to 1L, "freeze_reviewed" to true, "freeze_until" to "x")))
        assertTrue(DistributionFreeze.isCorrupt(mapOf("freeze_since" to "yesterday")))
        assertFalse(DistributionFreeze.isCorrupt(mapOf("freeze_since" to 1L)))
    }

    @Test
    fun `a filter that becomes known writes until in the same commit and still needs a review`() {
        val window = DistributionFreeze.windowAfter(unknownIncoming, mapOf("ignore_contacts_mode_incoming" to "none"), nowMs = 500L, lastUpdateMs = 300L)
        assertEquals(300L, window["freeze_since"])
        assertEquals(500L, window["freeze_until"])
        assertNull(window["freeze_reviewed"])
        val after = unknownIncoming - "ignore_contacts_mode_incoming" + mapOf("ignore_contacts_mode_incoming" to "none") + window.filterValues { it != null }
        assertTrue("a missing window means frozen until reviewed, never freeze ended with no review", DistributionFreeze.active(after))
    }

    @Test
    fun `a window opened by an earlier write keeps its since`() {
        val before = unknownIncoming + mapOf("freeze_since" to 111L)
        val window = DistributionFreeze.windowAfter(before, mapOf("ignore_contacts_mode_incoming" to "none"), nowMs = 500L, lastUpdateMs = 300L)
        assertFalse(window.containsKey("freeze_since"))
        assertEquals(500L, window["freeze_until"])
    }

    @Test
    fun `a write that changes no filter writes no window`() {
        assertEquals(emptyMap<String, Any?>(), DistributionFreeze.windowAfter(mapOf("theme_mode" to "dark"), mapOf("theme_mode" to "light"), 1L, 1L))
    }

    @Test
    fun `the review answer closes the judgement and owes the catch-up until the lift clears it`() {
        val answered = mapOf<String, Any?>("freeze_since" to 1L) + DistributionFreeze.reviewedWindow(900L)
        assertFalse(DistributionFreeze.active(answered))
        assertTrue(DistributionFreeze.catchupOwed(answered))
        assertTrue(DistributionFreeze.clearedWindow().keys.containsAll(DistributionFreeze.WINDOW_KEYS))
        assertTrue(DistributionFreeze.clearedWindow().values.all { it == null })
    }
}
