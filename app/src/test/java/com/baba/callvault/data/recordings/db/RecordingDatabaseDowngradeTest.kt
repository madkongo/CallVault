/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.DataFromNewerAppException
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G17-C (N2-047, design W3-G17 §5.2 and §10), `RecordingDatabaseDowngradeTest`: a file written by a newer schema, opened by THIS
 * build's own builder (the app's exact configuration, with no pre-read in front of it), refuses to open and keeps every table and
 * row: the catalog row and the merge manifest, which no folder walk can rebuild. Before G17-C the destructive fallback dropped them.
 * transcripts.db had no fallback and threw Room's generic "migration not found"; it now throws the same typed refusal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingDatabaseDowngradeTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun count(file: String, table: String): Int =
        SQLiteDatabase.openDatabase(context.getDatabasePath(file).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM $table", null).use { c -> c.moveToFirst(); c.getInt(0) }
        }

    private fun setVersion(file: String, version: Int) =
        SQLiteDatabase.openDatabase(context.getDatabasePath(file).path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = version }

    @Test
    fun `a newer recordings file opened by this build throws and keeps its rows and merge manifest`() = runBlocking {
        val file = "downgrade-recordings-test.db"
        context.deleteDatabase(file)
        val before = RecordingDatabase.build(context, file)
        before.recordingDao().upsert(RecordingEntry("m.ogg", localUri = "content://dev/m", lastModified = 1L, origin = RecordingOrigin.RECORDED))
        before.mergePartDao().insertAll(listOf(MergePartEntry("m.ogg", 0, "p1.ogg", 0, 10, 0L, 1_000L, 1L, 0L, 0L)))
        before.close()
        setVersion(file, RecordingDatabase.SCHEMA_VERSION + 1)

        val after = RecordingDatabase.build(context, file)
        try {
            after.recordingDao().count()
            fail("a downgrade must not open")
        } catch (e: DataFromNewerAppException) {
            assertEquals(RecordingDatabase.SCHEMA_VERSION + 1, e.found)
        } finally {
            after.close()
        }

        assertEquals("the catalog row is kept", 1, count(file, "recordings"))
        assertEquals("the merge manifest is kept", 1, count(file, "merge_parts"))
        context.deleteDatabase(file)
        Unit
    }

    @Test
    fun `a newer transcripts file opened by this build throws the typed refusal and keeps the note`() = runBlocking {
        val file = "downgrade-transcripts-test.db"
        context.deleteDatabase(file)
        val before = TranscriptDatabase.build(context, file)
        before.noteDao().upsertNote(RecordingNoteEntry("m.ogg", "my words", 1L))
        before.close()
        setVersion(file, TranscriptDatabase.SCHEMA_VERSION + 1)

        val after = TranscriptDatabase.build(context, file)
        try {
            after.noteDao().note("m.ogg")
            fail("a downgrade must not open")
        } catch (e: DataFromNewerAppException) {
            assertEquals(TranscriptDatabase.SCHEMA_VERSION + 1, e.found)
        } finally {
            after.close()
        }
        assertEquals(1, count(file, "recording_notes"))
        context.deleteDatabase(file)
        Unit
    }
}
