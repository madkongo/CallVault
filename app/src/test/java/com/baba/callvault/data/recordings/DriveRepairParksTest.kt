/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-029 (BabApps #431): a call judged "deleted in Drive" on a guess had its transcript, notes, star and tags cascaded
 * away. A partial listing from a provider still loading was taken for the folder's contents. Now the data is parked, and a
 * loading provider is no listing at all. Over a real content provider, the real catalog and the real databases.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveRepairParksTest {

    /** The Drive folder: lists `listed`, flagged loading while [loading] is set; every document open says "not found". */
    class DriveProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
            val cols = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val c = MatrixCursor(cols)
            fun value(col: String, name: String): Any? = when (col) {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME -> name
                DocumentsContract.Document.COLUMN_MIME_TYPE -> DocumentsContract.Document.MIME_TYPE_DIR
                DocumentsContract.Document.COLUMN_FLAGS -> DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
                else -> null
            }
            if (uri.path!!.endsWith("/children")) {
                listed.forEach { name -> c.addRow(cols.map { col -> value(col, name) }.toTypedArray()) }
                if (loading) c.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            } else {
                c.addRow(cols.map { col -> value(col, "root") }.toTypedArray())
            }
            return c
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
        companion object {
            var listed: List<String> = emptyList()
            var loading = false
        }
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val authority = "drive.test"
    private val driveOnly = "20240101_101010.000+0200_in_0501111111.ogg"
    private val stillThere = "20240102_101010.000+0200_in_0502222222.ogg"
    private val probed = mutableListOf<String>()

    private fun driveUri(name: String) = "content://$authority/tree/root/document/$name"

    @Before
    fun setUp(): Unit = runBlocking {
        DriveProvider.listed = listOf(stillThere)
        DriveProvider.loading = false
        Robolectric.setupContentProvider(DriveProvider::class.java, authority)
        AppPreferences(context).setDriveFolderUri("content://$authority/tree/root".toUri())
        AppPreferences(context).setRecordingFolderUri(null)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        dao.upsert(RecordingEntry(driveOnly, driveUri = driveUri(driveOnly), driveSizeBytes = 900L, lastModified = 5L))
        dao.upsert(RecordingEntry(stillThere, driveUri = driveUri(stillThere), driveSizeBytes = 900L, lastModified = 5L))
        tdb.noteDao().upsertNote(RecordingNoteEntry(driveOnly, "ring back Friday", 1L))
        tdb.favouriteDao().add(driveOnly)
        DriveCatalogRepair.presence = { _, uri -> probed += uri.toString(); DriveCatalogRepair.Presence.GONE }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        DriveCatalogRepair.presence = DriveCatalogRepair::presenceOf
        ForgottenRecordings.all(context).forEach {
            TranscriptCascade.deleteFor(context, listOf(it.key), CascadeReason.USER_DELETE)
            ForgottenRecordings.remove(context, it.key)
        }
        TranscriptCascade.deleteFor(context, listOf(driveOnly), CascadeReason.USER_DELETE)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        AppPreferences(context).setDriveFolderUri(null)
    }

    @Test
    fun `a Drive-only call judged gone has its data parked, never cascaded away`() = runBlocking {
        DriveCatalogRepair.forgetDeleted(context)

        assertNull("the row is forgotten", dao.findByName(driveOnly))
        val parked = ForgottenRecordings.all(context).single()
        assertEquals(driveOnly, parked.name)
        assertEquals("the note went with the key, not into the bin", "ring back Friday", tdb.noteDao().note(parked.key)?.text)
        assertTrue("so did the star", tdb.favouriteDao().isFavourite(parked.key))
        assertNull("nothing is left under the old name for another file to pick up", tdb.noteDao().note(driveOnly))
        assertNotNull("a copy still listed is untouched", dao.findByName(stillThere))
    }

    @Test
    fun `a provider still loading the folder is no listing - nothing is opened, judged or forgotten`() = runBlocking {
        DriveProvider.loading = true

        val forgotten = DriveCatalogRepair.forgetDeleted(context)

        assertEquals(0, forgotten)
        assertEquals("no blind open-checks", emptyList<String>(), probed)
        assertNotNull(dao.findByName(driveOnly))
        assertEquals("ring back Friday", tdb.noteDao().note(driveOnly)?.text)
        assertTrue(ForgottenRecordings.all(context).isEmpty())
    }

    @Test
    fun `a gone Drive-only call with no data is just forgotten`() = runBlocking {
        TranscriptCascade.deleteFor(context, listOf(driveOnly), CascadeReason.USER_DELETE)

        DriveCatalogRepair.forgetDeleted(context)

        assertNull(dao.findByName(driveOnly))
        assertTrue(ForgottenRecordings.all(context).isEmpty())
    }

    @Test
    fun `a call that still has its device copy only loses the Drive reference`() = runBlocking {
        dao.upsert(RecordingEntry(driveOnly, localUri = "content://dev/$driveOnly", driveUri = driveUri(driveOnly), localSizeBytes = 900L, driveSizeBytes = 900L, lastModified = 5L))

        DriveCatalogRepair.forgetDeleted(context)

        val row = dao.findByName(driveOnly)!!
        assertNull(row.driveUri)
        assertEquals("content://dev/$driveOnly", row.localUri)
        assertEquals("ring back Friday", tdb.noteDao().note(driveOnly)?.text)
        assertTrue(ForgottenRecordings.all(context).isEmpty())
    }
}
