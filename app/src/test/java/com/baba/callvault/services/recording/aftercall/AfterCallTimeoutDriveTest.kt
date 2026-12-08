/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.aftercall

import android.net.Uri
import com.baba.callvault.services.recording.aftercall.AfterCallTimeoutDrive.KeepReason
import com.baba.callvault.services.recording.aftercall.AfterCallTimeoutDrive.Listed
import com.baba.callvault.services.recording.aftercall.AfterCallTimeoutDrive.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The timeout Delete may take the Drive copy only when it is exactly what this phone uploaded (R3-H1, S9). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallTimeoutDriveTest {

    private val name = "20261206_101500_in_0501234567.ogg"
    private val json = "20261206_101500_in_0501234567.json"
    private val audioId = AfterCallDecisions.UploadId("content://drive/doc/a1", 5_000, 1_700_000_000_000)
    private val jsonId = AfterCallDecisions.UploadId("content://drive/doc/j1", 300, 1_700_000_000_500)
    private val asked = 1_700_000_000_000L - 60_000L

    private fun held(audio: AfterCallDecisions.UploadId? = audioId, sidecar: AfterCallDecisions.UploadId? = null) = AfterCallDecisions.Held(
        displayName = name, uri = Uri.parse("content://phone/doc/$name"), mimeType = "audio/ogg", askedAt = asked, isVoip = false,
        uploadedAudio = audio, uploadedSidecar = sidecar,
    )

    private val audioDoc = Listed(name, audioId.uri, audioId.size, audioId.mtime)
    private val jsonDoc = Listed(json, jsonId.uri, jsonId.size, jsonId.mtime)

    private fun decide(h: AfterCallDecisions.Held, listing: List<Listed>?, own: (String) -> Boolean? = { true }) =
        AfterCallTimeoutDrive.decide(h, listing, own) { true }

    @Test
    fun `an unchanged own upload is deleted by its exact URIs, audio and sidecar`() {
        val v = decide(held(sidecar = jsonId), listOf(audioDoc, jsonDoc))
        assertEquals(listOf(Uri.parse(audioId.uri), Uri.parse(jsonId.uri)), (v as Verdict.Delete).uris)
        assertEquals(listOf(Uri.parse(audioId.uri)), (decide(held(), listOf(audioDoc)) as Verdict.Delete).uris)
    }

    @Test
    fun `each way the Drive copy can differ keeps it`() {
        fun keep(v: Verdict) = (v as Verdict.Keep).reason
        assertEquals("no upload identity", KeepReason.NO_UPLOAD_ID, keep(decide(held(audio = null), listOf(audioDoc))))
        assertEquals("folder unreadable", KeepReason.UNREADABLE, keep(decide(held(), null)))
        assertEquals("size changed", KeepReason.CHANGED, keep(decide(held(), listOf(audioDoc.copy(size = 5_001)))))
        assertEquals("mtime changed", KeepReason.CHANGED, keep(decide(held(), listOf(audioDoc.copy(mtime = audioId.mtime + 1)))))
        assertEquals("uri gone", KeepReason.CHANGED, keep(decide(held(), emptyList())))
        assertEquals("a .md of that call from another phone", KeepReason.OTHER_FILE, keep(decide(held(), listOf(audioDoc, Listed("20261206_101500_in_0501234567.md", "content://drive/doc/m", 9, 9)))))
        assertEquals("a .json that this phone did not upload", KeepReason.SIDECAR_MISSING, keep(decide(held(), listOf(audioDoc, jsonDoc))))
        assertEquals("sidecar changed", KeepReason.CHANGED, keep(decide(held(sidecar = jsonId), listOf(audioDoc, jsonDoc.copy(size = 301)))))
        assertEquals("sidecar gone", KeepReason.CHANGED, keep(decide(held(sidecar = jsonId), listOf(audioDoc))))
    }

    @Test
    fun `a fresh call that this phone did not write keeps the Drive copy, one in its catalog or an old one does not (S9)`() {
        val other = Listed("20261206_120000_in_0509999999.ogg", "content://drive/doc/o", 1, asked + 10_000)
        assertEquals(KeepReason.OTHER_PHONE, ((decide(held(), listOf(audioDoc, other), own = { false })) as Verdict.Keep).reason)
        assertTrue("this phone's catalog has it", decide(held(), listOf(audioDoc, other), own = { true }) is Verdict.Delete)
        assertTrue("older than the question", decide(held(), listOf(audioDoc, other.copy(mtime = asked - 1)), own = { false }) is Verdict.Delete)
        assertEquals("catalog unreadable", KeepReason.UNREADABLE, ((decide(held(), listOf(audioDoc, other), own = { null })) as Verdict.Keep).reason)
        assertTrue("not a CallVault name", AfterCallTimeoutDrive.decide(held(), listOf(audioDoc, other), { false }) { false } is Verdict.Delete)
    }

    @Test
    fun `an audio whose modified time is unknown counts as fresh, so another phone's call is never missed`() {
        val unknownAge = Listed("20261206_120000_in_0509999999.ogg", "content://drive/doc/o", 1, -1L)
        assertEquals(KeepReason.OTHER_PHONE, ((decide(held(), listOf(audioDoc, unknownAge), own = { false })) as Verdict.Keep).reason)
        assertTrue("unless this phone wrote it", decide(held(), listOf(audioDoc, unknownAge), own = { true }) is Verdict.Delete)
    }

    @Test
    fun `a Drive copy that was renamed is not ours any more`() {
        val renamed = audioDoc.copy(name = "Dinner with Dana.ogg")
        assertEquals(KeepReason.CHANGED, ((decide(held(), listOf(renamed))) as Verdict.Keep).reason)
        val sidecarRenamed = jsonDoc.copy(name = "notes.json")
        assertTrue("a sidecar under another name is no sidecar of this call", decide(held(sidecar = jsonId), listOf(audioDoc, sidecarRenamed)) is Verdict.Keep)
    }

    @Test
    fun `the same document under another URI spelling is still the same document`() {
        val h = held(audio = AfterCallDecisions.UploadId("content://com.example.docs/document/abc123", 5_000, 1_700_000_000_000))
        val listed = Listed(name, "content://com.example.docs/tree/folder1/document/abc123", 5_000, 1_700_000_000_000)
        val v = decide(h, listOf(listed))
        assertTrue("by document id, not by text: $v", v is Verdict.Delete)
        val otherDoc = listed.copy(uri = "content://com.example.docs/tree/folder1/document/zzz")
        assertEquals(KeepReason.CHANGED, ((decide(h, listOf(otherDoc))) as Verdict.Keep).reason)
    }
}
