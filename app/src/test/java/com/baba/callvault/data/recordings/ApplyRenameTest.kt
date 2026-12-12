/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.DeviceFolderRescan.Listed
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.TranscriptionInFlight
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** C100: re-linking a renamed call is all-or-nothing across the catalog and the transcript database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApplyRenameTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val from = "apply-old.ogg"
    private val to = "apply-new.ogg"

    private fun rename() = RenameMatcher.Rename(
        RenameMatcher.Gone(from, "content://dev/$from", 900L, 5L, null),
        Listed(to, "content://dev/$to", 900L, 5L),
    )

    private suspend fun seed() {
        RecordingCatalog.recordLocal(context, from, "content://dev/$from".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)
        TranscriptDatabase.get(context).noteDao().upsertNote(RecordingNoteEntry(from, "keep me", 1L))
    }

    @Before
    fun clean() = runBlocking {
        // Shared databases: nothing of an earlier test may be under either name.
        RecordingCatalog.removeName(context, from, CascadeReason.USER_DELETE)
        RecordingCatalog.removeName(context, to, CascadeReason.USER_DELETE)
    }

    @After
    fun release() = TranscriptionInFlight.releaseAll()

    @Test
    fun `a rename moves the data and the row`() = runBlocking {
        seed()

        val result = DeviceFolderRescan.applyRename(context, rename())

        assertEquals(DeviceFolderRescan.RenameResult.RELINKED, result)
        assertEquals("keep me", TranscriptDatabase.get(context).noteDao().note(to)?.text)
        assertTrue(RecordingCatalog.all(context).any { it.displayName == to })
    }

    @Test
    fun `no catalog row under the old name means nothing is moved`() = runBlocking {
        TranscriptDatabase.get(context).noteDao().upsertNote(RecordingNoteEntry(from, "keep me", 1L))

        val result = DeviceFolderRescan.applyRename(context, rename())

        assertEquals(DeviceFolderRescan.RenameResult.NOT_LINKED, result)
        assertEquals("keep me", TranscriptDatabase.get(context).noteDao().note(from)?.text)
        assertNull(TranscriptDatabase.get(context).noteDao().note(to))
    }

    @Test
    fun `a catalog failure puts the data back under the old name`() = runBlocking {
        seed()

        val result = DeviceFolderRescan.applyRename(context, rename(), catalogRename = { _, _, _, _, _, _ -> false })

        assertEquals(DeviceFolderRescan.RenameResult.NOT_LINKED, result)
        assertEquals("keep me", TranscriptDatabase.get(context).noteDao().note(from)?.text)
        assertNull(TranscriptDatabase.get(context).noteDao().note(to))
    }

    @Test
    fun `a file being transcribed is not re-linked now, and not forgotten either`() = runBlocking {
        seed()
        TranscriptionInFlight.claim(from)

        val result = DeviceFolderRescan.applyRename(context, rename())

        assertEquals(DeviceFolderRescan.RenameResult.DEFERRED, result)
        assertEquals("keep me", TranscriptDatabase.get(context).noteDao().note(from)?.text)
        assertFalse(RecordingCatalog.all(context).any { it.displayName == to })
    }
}
