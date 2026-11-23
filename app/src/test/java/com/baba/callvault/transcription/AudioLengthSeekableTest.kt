/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.transcription.cloud.UploadFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** C122: a length worked out by scanning must not make an unseekable file look cuttable into passes. */
class AudioLengthSeekableTest {

    private val twentyMinutesMs = 20 * 60_000L

    @Test
    fun a_declared_length_is_used_to_cut_the_file_into_passes() {
        val length = AudioDecoder.Length(twentyMinutesMs, declared = true)

        assertEquals(twentyMinutesMs, length.seekableMs)
        assertTrue(ChunkPlan.plan(length.seekableMs).size > 1)
    }

    @Test
    fun a_scanned_length_plans_one_whole_file_pass() {
        val length = AudioDecoder.Length(twentyMinutesMs, declared = false)

        assertEquals(0L, length.seekableMs)
        val plan = ChunkPlan.plan(length.seekableMs)
        assertEquals(1, plan.size)
        assertEquals(0L, plan.single().decodeFromMs)
    }

    @Test
    fun the_scanned_length_is_still_available_for_display() {
        assertEquals(twentyMinutesMs, AudioDecoder.Length(twentyMinutesMs, declared = false).ms)
    }

    @Test
    fun a_file_whose_length_could_not_be_read_is_not_seekable() {
        assertEquals(0L, AudioDecoder.Length.UNKNOWN.seekableMs)
    }

    @Test
    fun a_scanned_length_still_keeps_a_long_file_from_going_up_whole() {
        // How long it is and whether it can be cut are different questions: the scanned 20 minutes is good enough to
        // refuse one 20-minute request (BabApps item 106), though not to seek.
        val length = AudioDecoder.Length(twentyMinutesMs, declared = false)

        assertFalse(UploadFormat.sendsWhole("call.ogg", 1_000_000L, length.ms))
        assertTrue(UploadFormat.sendsWhole("call.ogg", 1_000_000L, AudioDecoder.Length(4 * 60_000L, declared = false).ms))
    }
}
