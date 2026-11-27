/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which recordings go up as they are, and in one request. */
class UploadFormatTest {

    // ── Upload format ───────────────────────────────────────────────────────────────────────

    @Test
    fun `recordings go up as they are when the services take their container`() {
        assertEquals(UploadFormat.Named("audio.ogg", "audio/ogg"), UploadFormat.forFileName("Alice_20261029.ogg"))
        assertEquals(UploadFormat.Named("audio.ogg", "audio/ogg"), UploadFormat.forFileName("note.OPUS"))
        assertEquals("audio/mp4", UploadFormat.forFileName("call.m4a")!!.contentType)
        assertNull(UploadFormat.forFileName("voice.amr"))
        assertNull(UploadFormat.forFileName("no-extension"))
        assertNull(UploadFormat.forFileName(null))
    }

    @Test
    fun `a call of known length under both caps goes in one request, with no seam`() {
        // 📐 9.4 min of Opus at the default 24 kbps is about 1.7 MB. Flipped by G10-E (§5.1): this used to pass with an
        // UNKNOWN length (the size alone decided); an unknown length now goes whole only up to 600 KB.
        assertTrue(UploadFormat.sendsWhole("call.ogg", 1_700_000L, 564_000L))
        assertFalse(UploadFormat.sendsWhole("call.ogg", UploadFormat.SINGLE_UPLOAD_MAX_BYTES + 1, 60_000L))
        assertFalse(UploadFormat.sendsWhole("call.amr", 1_000L, 60_000L))
        assertFalse(UploadFormat.sendsWhole("call.ogg", 0L, 60_000L))
        // Flipped by G10-E: 10.8 MB of unknown length (60 min at 24 kbps) no longer goes whole; it goes in container pieces.
        assertFalse(UploadFormat.sendsWhole("call.ogg", 60L * 60 * 24_000 / 8, 0L))
    }

    @Test
    fun `an unknown length goes whole only up to 600 KB (G10 §5_1)`() {
        // §11: "UploadFormatTest: unknown length at 601 KB → not whole (RED); 600 KB → whole."
        assertFalse(UploadFormat.sendsWhole("call.ogg", 601L * 1024, 0L))
        assertTrue(UploadFormat.sendsWhole("call.ogg", 600L * 1024, 0L))
        assertFalse(UploadFormat.sendsWhole("call.ogg", 601L * 1024, null))
        assertTrue(UploadFormat.sendsWhole("call.ogg", 600L * 1024, null))
        assertFalse(UploadFormat.sendsWhole("call.ogg", 601L * 1024, -1L))
        assertTrue(UploadFormat.isUnknownLength(0L) && UploadFormat.isUnknownLength(null) && !UploadFormat.isUnknownLength(1L))
    }

    @Test
    fun `a call longer than the cap goes in passes even when its file is small`() {
        val max = UploadFormat.SINGLE_UPLOAD_MAX_DURATION_MS
        // The reporter's 48 min call: 11.8 MB, under the size cap, but too long to answer in one wait.
        assertFalse(UploadFormat.sendsWhole("call.ogg", 11_788_396L, 48 * 60_000L))
        assertFalse(UploadFormat.sendsWhole("call.ogg", 1_000_000L, max + 1))
        // 8 min goes whole, and so does exactly the cap.
        assertTrue(UploadFormat.sendsWhole("call.ogg", 1_500_000L, 8 * 60_000L))
        assertTrue(UploadFormat.sendsWhole("call.ogg", 1_500_000L, max))
        // Unknown length (flipped by G10-E §5.1: was "the size decides, as before"): 1.5 MB is over 600 KB, so not whole.
        assertFalse(UploadFormat.sendsWhole("call.ogg", 1_500_000L, 0L))
    }

    @Test
    fun `passes are remuxed only from codecs the muxer writes`() {
        assertEquals("audio/ogg", UploadFormat.forRemuxedCodec("audio/opus")!!.contentType)
        assertEquals("audio/mp4", UploadFormat.forRemuxedCodec("audio/mp4a-latm")!!.contentType)
        assertNull(UploadFormat.forRemuxedCodec("audio/3gpp"))
    }
}
