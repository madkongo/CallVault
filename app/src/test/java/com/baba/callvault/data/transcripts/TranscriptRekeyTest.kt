/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.db.RecordingFavouriteEntry
import com.baba.callvault.data.transcripts.db.RecordingFlagEntry
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * C100: a recording renamed in a file manager keeps its transcript, note, star, tags and marks. Everything keyed by
 * the old name moves to the new one; nothing is deleted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptRekeyTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Every name these tests write, in either database. */
    private val names = listOf(
        "rekey-old.ogg", "rekey-new.ogg", "rekey-search-old.ogg", "rekey-search-new.ogg", "rekey-a.ogg", "rekey-b.ogg",
        "rekey-nothing.ogg", "rekey-nothing-2.ogg", "rekey-cat-old.ogg", "rekey-cat-new.ogg", "rekey-forget.ogg", "rekey-userdelete.ogg",
        "part-old.ogg", "part-new.ogg", "m.ogg",
    )

    /**
     * The databases are process-wide singletons shared by every test in the JVM: rows left here broke other tests in a full run (a
     * leftover catalog row made RecordingNoteTest see a catalog it expects empty). Each test leaves both databases as it found them.
     */
    @After
    fun cleanUp(): Unit = runBlocking {
        val rdb = com.baba.callvault.data.recordings.db.RecordingDatabase.get(context)
        names.forEach { rdb.recordingDao().deleteByName(it) }
        rdb.mergePartDao().deleteParts("m.ogg")
        TranscriptCascade.deleteFor(context, names, CascadeReason.USER_DELETE)
    }

    private suspend fun seed(name: String) {
        val db = TranscriptDatabase.get(context)
        db.transcriptDao().upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, modelId = "m"))
        db.transcriptDao().replaceSegments(name, listOf(TranscriptSegmentEntry(displayName = name, startMs = 0, endMs = 1, text = "hello there")))
        db.noteDao().upsertNote(RecordingNoteEntry(name, "ring back Friday", 1L))
        db.favouriteDao().add(name)
        db.tagDao().add(RecordingTagEntry(name, "work"))
        db.flagDao().upsertAll(listOf(RecordingFlagEntry(name, 1_000L)))
    }

    @Test
    fun `renaming moves the transcript, note, star, tag and mark to the new name`() = runBlocking {
        val from = "rekey-old.ogg"
        val to = "rekey-new.ogg"
        seed(from)

        val moved = TranscriptRekey.rename(context, from, to)

        val db = TranscriptDatabase.get(context)
        assertTrue(moved)
        assertEquals(TranscriptState.DONE, db.transcriptDao().observe(to).first()?.transcript?.state)
        assertNull("nothing is left under the old name", db.transcriptDao().observe(from).first())
        assertEquals("ring back Friday", db.noteDao().note(to)?.text)
        assertTrue(db.favouriteDao().isFavourite(to))
        assertEquals(listOf(1_000L), db.flagDao().flagsFor(to))
        assertEquals(listOf("work"), db.tagDao().tagsFor(to))
        assertTrue(db.flagDao().flagsFor(from).isEmpty())
    }

    @Test
    fun `the search index follows the transcript to its new name`() = runBlocking {
        val from = "rekey-search-old.ogg"
        val to = "rekey-search-new.ogg"
        seed(from)

        TranscriptRekey.rename(context, from, to)

        val hits = TranscriptDatabase.get(context).transcriptDao().search("hello*").map { it.displayName }
        assertTrue("found under the new name", to in hits)
        assertFalse("not under the old one", from in hits)
    }

    @Test
    fun `a name that already has its own data is left alone`() = runBlocking {
        val from = "rekey-a.ogg"
        val to = "rekey-b.ogg"
        seed(from)
        seed(to)

        val moved = TranscriptRekey.rename(context, from, to)

        assertFalse("two calls' notes are never merged by a guess", moved)
        assertNotNull(TranscriptDatabase.get(context).transcriptDao().observe(from).first())
    }

    @Test
    fun `renaming a recording with no data is harmless`() = runBlocking {
        assertTrue(TranscriptRekey.rename(context, "rekey-nothing.ogg", "rekey-nothing-2.ogg"))
    }

    @Test
    fun `a catalog row moves to the new name keeping its Drive copy only as a flagged, unproven reference, and without a cascade`() = runBlocking {
        val from = "rekey-cat-old.ogg"
        val to = "rekey-cat-new.ogg"
        RecordingCatalog.recordLocal(context, from, "content://dev/$from".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)
        RecordingCatalog.markDrive(context, from, "content://drive/1".toUri(), 900L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        seed(from)

        val moved = RecordingCatalog.renameLocal(context, from, to, "content://dev/$to".toUri(), 900L, 5L)

        val rows = RecordingCatalog.all(context).associateBy { it.displayName }
        assertTrue(moved)
        assertNull("the old row is gone", rows[from])
        assertEquals("content://dev/$to", rows[to]?.localUri)
        // N2-003 (BabApps #431): the Drive copy is renamed with the call; here Drive's size cannot be proven, so it is not renamed. The row
        // keeps tracking it under the old name, flagged, but it is NO proof of a backup for the new name (no size), so the sweep cannot
        // delete the device copy on it; the upload of the new name proves it.
        assertEquals("content://drive/1", rows[to]?.driveUri)
        assertTrue(rows[to]?.driveNameStale == true)
        assertNull(rows[to]?.driveSizeBytes)
        assertNotNull("and the transcript was not cascaded away", TranscriptDatabase.get(context).transcriptDao().observe(from).first())
    }

    @Test
    fun `forgetting a copy in a rescan keeps the transcript, note and tags`() = runBlocking {
        val name = "rekey-forget.ogg"
        RecordingCatalog.recordLocal(context, name, "content://dev/$name".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)
        seed(name)

        RecordingCatalog.removeCopyByUri(context, "content://dev/$name".toUri(), reason = null)

        assertNull("the row is gone", RecordingCatalog.all(context).firstOrNull { it.displayName == name })
        val db = TranscriptDatabase.get(context)
        assertNotNull(db.transcriptDao().observe(name).first())
        assertEquals("ring back Friday", db.noteDao().note(name)?.text)
        assertEquals(listOf("work"), db.tagDao().tagsFor(name))
    }

    @Test
    fun `a user delete still removes everything`() = runBlocking {
        val name = "rekey-userdelete.ogg"
        RecordingCatalog.recordLocal(context, name, "content://dev/$name".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)
        seed(name)

        RecordingCatalog.removeCopyByUri(context, "content://dev/$name".toUri(), CascadeReason.USER_DELETE)

        assertNull(TranscriptDatabase.get(context).transcriptDao().observe(name).first())
    }

    @Test
    fun `a renamed hidden merge part keeps its place in the manifest`() = runBlocking {
        val db = com.baba.callvault.data.recordings.db.RecordingDatabase.get(context)
        db.mergePartDao().insertAll(listOf(com.baba.callvault.data.recordings.db.MergePartEntry("m.ogg", 0, "part-old.ogg", 0, 1, 0L, 1L, 0L, 0L, 0L)))

        db.mergePartDao().renamePart("part-old.ogg", "part-new.ogg")

        assertEquals("part-new.ogg", db.mergePartDao().partsOf("m.ogg").single().partName)
    }
}
