/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-E2 (design §5c step 6, r2 L2): the optional `superseded_by` field of the user block, through G01's sidecar schema. Old files
 * without it read as before; a copied sidecar never inherits it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserBlockSupersededTest {
    private val block = UserBlock(contentKey = "v1:100:abc", starred = true, tags = listOf("work"), rev = 3, updatedMs = 5, origin = "o1")
    private val bcr = """{"timestamp_unix_ms": 1, "direction": "in", "callvault": {"version": 1, "speaker_turns": [1, 2]}}"""

    private fun read(text: String) = (UserBlockFormat.read(text) as UserRead.Present).block

    @Test
    fun `the field round-trips, and a file without it reads null`() {
        val written = UserBlockFormat.write(bcr, block.copy(supersededBy = "call (repaired).m4a"))
        assertEquals("call (repaired).m4a", read(written).supersededBy)
        assertNull(read(UserBlockFormat.write(bcr, block)).supersededBy)
    }

    @Test
    fun `a block that only carries the mark is not empty, so it is never deleted as an empty user-only file`() {
        assertFalse(UserBlock(null, false, emptyList(), 0, 0, supersededBy = "x (repaired).m4a").isEmpty)
        assertTrue(UserBlock(null, false, emptyList(), 0, 0).isEmpty)
    }

    @Test
    fun `a copied sidecar keeps every key, the star and the tags, and loses the mark and the content key`() {
        val original = UserBlockFormat.write(bcr, block.copy(supersededBy = "call (repaired).m4a"))
        val copy = UserBlockFormat.forCopy(original)
        val b = read(copy)
        assertNull(b.supersededBy)
        assertNull(b.contentKey)
        assertTrue(b.starred)
        assertEquals(listOf("work"), b.tags)
        val root = JSONObject(copy)
        assertEquals("in", root.getString("direction"))
        assertEquals(2, root.getJSONObject("callvault").getJSONArray("speaker_turns").length())
    }

    @Test
    fun `text that does not parse is copied as it is`() {
        assertEquals("{torn", UserBlockFormat.forCopy("{torn"))
    }

    @Test
    fun `the mark is added to a starred block, keeping the star, tags and every other key`() {
        val marked = UserBlockFormat.withSupersededBy(UserBlockFormat.write(bcr, block), "call (repaired).m4a", 9L, "o2")!!
        val b = read(marked)
        assertEquals("call (repaired).m4a", b.supersededBy)
        assertTrue(b.starred)
        assertEquals(listOf("work"), b.tags)
        assertEquals("in", JSONObject(marked).getString("direction"))
    }

    @Test
    fun `an original with no sidecar, or one with no user block, gets a block with only the mark`() {
        val fresh = read(UserBlockFormat.withSupersededBy(null, "call (repaired).m4a", 9L, "o2")!!)
        assertEquals("call (repaired).m4a", fresh.supersededBy)
        assertFalse(fresh.starred)
        val fromBcr = UserBlockFormat.withSupersededBy(bcr, "call (repaired).m4a", 9L, "o2")!!
        assertEquals("call (repaired).m4a", read(fromBcr).supersededBy)
        assertEquals(1L, JSONObject(fromBcr).getLong("timestamp_unix_ms"))
    }

    @Test
    fun `a newer schema or torn JSON is never written over`() {
        val newer = """{"callvault": {"version": 2, "user": {"schema": 99}}}"""
        assertNull(UserBlockFormat.withSupersededBy(newer, "x (repaired).m4a", 9L, "o2"))
        assertNull(UserBlockFormat.withSupersededBy("{torn", "x (repaired).m4a", 9L, "o2"))
    }
}
