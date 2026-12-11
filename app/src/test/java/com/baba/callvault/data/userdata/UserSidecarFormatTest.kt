/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import com.baba.callvault.system.interop.BcrMetadata
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The user block in the `.json` sidecar (BabApps #431): what a reader makes of a file, and what a write keeps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserSidecarFormatTest {

    private val block = UserBlock(
        contentKey = "v1:100:abc", starred = true, tags = listOf("lawyer", "flat"), rev = 7, updatedMs = 1_795_600_000_000L,
        mergedFrom = listOf(MergedFrom("a.ogg", "v1:1:aa", 0, 61_200, frameStart = 0, frameCount = 10, encoderDelayUs = 21_333, encoderPaddingUs = 5, originalLastModified = 9)),
    )

    @Test
    fun `a block with no content key reads back with none, not with the text null`() {
        val withoutKey = UserBlock(null, true, listOf("a"), 1, 5L, mergedFrom = listOf(MergedFrom("x.ogg", null, 0, 1_000)))

        val read = UserBlockFormat.read(UserBlockFormat.write(null, withoutKey)) as UserRead.Present

        assertEquals(withoutKey, read.block)
        assertNull(read.block.contentKey)
    }

    @Test
    fun `a v1 callvault block parses as no information, never as unstarred`() {
        val v1 = """{"timestamp_unix_ms":1,"callvault":{"version":1,"near_channel":"A"}}"""

        assertEquals(UserRead.NoInfo, UserBlockFormat.read(v1))
    }

    @Test
    fun `a file with no callvault block at all is no information`() {
        assertEquals(UserRead.NoInfo, UserBlockFormat.read("""{"timestamp_unix_ms":1}"""))
    }

    @Test
    fun `torn json, a null read and a newer schema are unreadable, which protects the file`() {
        assertTrue(UserBlockFormat.read("""{"callvault":{"user":{"star""") is UserRead.Unreadable)
        assertTrue(UserBlockFormat.read(null) is UserRead.Unreadable)
        assertTrue(UserBlockFormat.read("""{"callvault":{"user":{"schema":2,"starred":true}}}""") is UserRead.Unreadable)
    }

    @Test
    fun `a block survives a write and a read`() {
        val text = UserBlockFormat.write(null, block)

        val read = UserBlockFormat.read(text) as UserRead.Present
        assertEquals(block, read.block)
    }

    @Test
    fun `a details-off file holds only the user block and no BCR key`() {
        val text = UserBlockFormat.write(null, block)

        val root = JSONObject(text)
        assertEquals(setOf("callvault"), root.keys().asSequence().toSet())
        assertEquals(UserBlockFormat.CALLVAULT_BLOCK_VERSION, root.getJSONObject("callvault").getInt("version"))
        assertTrue(UserBlockFormat.isUserOnly(text))
        assertFalse("no number or contact", text.contains("phone_number") || text.contains("contact_name"))
    }

    @Test
    fun `writing the block keeps every other key in the file, unknown ones too`() {
        val existing = """{"timestamp_unix_ms":5,"future_key":{"x":1},"callvault":{"version":1,"near_channel":"B","speaker_turns":"0:A","new_thing":3}}"""

        val text = UserBlockFormat.write(existing, block)

        val root = JSONObject(text)
        assertEquals(5L, root.getLong("timestamp_unix_ms"))
        assertEquals(1, root.getJSONObject("future_key").getInt("x"))
        val cv = root.getJSONObject("callvault")
        assertEquals("B", cv.getString("near_channel"))
        assertEquals("0:A", cv.getString("speaker_turns"))
        assertEquals(3, cv.getInt("new_thing"))
        assertFalse("a BCR file is not a user-only file", UserBlockFormat.isUserOnly(text))
        assertTrue(UserBlockFormat.read(text) is UserRead.Present)
    }

    @Test
    fun `the call-end rewrite of the details file keeps the existing user block`() {
        val existing = UserBlockFormat.write(null, block)
        val fresh = BcrMetadata.build(
            BcrMetadata.Input(
                timestampUnixMs = 1L, packageName = "com.android.phone", direction = "in", phoneNumber = null, contactName = null,
                formatType = "OGG/Opus", mimeTypeContainer = "audio/ogg", mimeTypeAudio = "audio/opus", parameterType = "bitrate",
                parameter = 32000, sampleRate = 48000, channelCount = 1, durationSecsEncoded = 3.0,
            )
        )

        val merged = UserBlockFormat.carryUserBlock(fresh, existing)

        val read = UserBlockFormat.read(merged) as UserRead.Present
        assertEquals(block, read.block)
        assertEquals("the BCR fields are the new ones", 1L, JSONObject(merged).getLong("timestamp_unix_ms"))
        assertEquals(UserBlockFormat.CALLVAULT_BLOCK_VERSION, JSONObject(merged).getJSONObject("callvault").getInt("version"))
    }

    @Test
    fun `the call-end rewrite over a file with no user block, or an unreadable one, adds none`() {
        val fresh = """{"timestamp_unix_ms":1,"callvault":{"version":2}}"""

        assertNull(JSONObject(UserBlockFormat.carryUserBlock(fresh, """{"callvault":{"version":1}}""")).getJSONObject("callvault").optJSONObject("user"))
        assertNull(JSONObject(UserBlockFormat.carryUserBlock(fresh, "{torn")).getJSONObject("callvault").optJSONObject("user"))
        assertNull(JSONObject(UserBlockFormat.carryUserBlock(fresh, null)).getJSONObject("callvault").optJSONObject("user"))
    }

    @Test
    fun `the callvault block version is 2`() {
        val built = BcrMetadata.build(
            BcrMetadata.Input(
                timestampUnixMs = 1L, packageName = null, direction = null, phoneNumber = null, contactName = null,
                formatType = "t", mimeTypeContainer = "c", mimeTypeAudio = "a", parameterType = "bitrate", parameter = 1,
                sampleRate = null, channelCount = null, durationSecsEncoded = null,
            )
        )

        assertEquals(2, JSONObject(built).getJSONObject("callvault").getInt("version"))
    }
}
