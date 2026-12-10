/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.testing.IsolatedDbRule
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
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.trash.TrashedKeys
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #539 through the real sync sweep: a call in the trash is never uploaded (its phone copy marked in place, or a trash still MOVING
 * with its catalog row not yet dropped), nor its details file beside it. An unreadable trash uploads nothing this run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncSweepTrashTest {
    @get:Rule val isolatedDb = IsolatedDbRule()

    /** The device recording folder: a tree "root" holding [FILES]. */
    class SourceProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
            val cols = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val c = MatrixCursor(cols)
            if (uri.path!!.endsWith("/children")) {
                FILES.forEach { name -> c.addRow(cols.map { col -> value(col, name) }.toTypedArray()) }
            } else {
                val id = DocumentsContract.getDocumentId(uri)
                c.addRow(cols.map { col -> if (id == "root") rootValue(col) else value(col, id) }.toTypedArray())
            }
            return c
        }
        private fun value(col: String, name: String): Any? = when (col) {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> name
            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> name
            DocumentsContract.Document.COLUMN_SIZE -> 40_000L
            DocumentsContract.Document.COLUMN_MIME_TYPE -> if (name.endsWith(".json")) "application/json" else "audio/mp4"
            DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 1_000L
            DocumentsContract.Document.COLUMN_FLAGS -> 0
            else -> null
        }
        private fun rootValue(col: String): Any? = when (col) {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "root"
            DocumentsContract.Document.COLUMN_MIME_TYPE -> DocumentsContract.Document.MIME_TYPE_DIR
            DocumentsContract.Document.COLUMN_FLAGS -> DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
            else -> null
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    /** Lists an empty Drive folder and records every copy request; each copy "fails", so nothing is stamped. */
    private class FakeCopier : DriveCopier {
        val copies = ArrayList<String>()
        override val where = "fake copier"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome =
            if (what == DriveCopyProtocol.MSG_LIST) {
                DriveCopyClient.Outcome.Reply(DriveCopyProtocol.listReply(DriveCopyProtocol.Listing(emptyList(), emptyList(), emptyList())))
            } else {
                val r = DriveCopyProtocol.readCopyRequest(data)!!
                copies += r.name
                DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(SafHelper.CopyResult.Failed("test: not copied"), CopyTimings(), -1L, r.name))
            }
        override fun close() = Unit
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tree = "content://$SOURCE/tree/root".toUri()
    private val copier = FakeCopier()

    private fun entry(name: String) = TrashEntry(
        displayName = name, kind = TrashKind.RECORDING, state = TrashState.MOVING, hidesName = true, trashedAt = 1L, keepDays = 30,
        localPlacement = LocalPlacement.MARKED, origLocalUri = DocumentsContract.buildDocumentUriUsingTree(tree, name).toString(),
        localParentUri = null, trashLocalUri = null, localSize = 40_000L, localModified = 1_000L, driveUri = null, driveSize = null,
        driveModified = null, sidecarUris = "", catalogJson = null, label = null, appKey = null, durationMs = null, bytes = 40_000L, lastTryAt = 0L,
    )

    @Before
    fun setUp() = runBlocking {
        Robolectric.setupContentProvider(SourceProvider::class.java, SOURCE)
        AppPreferences(context).apply {
            setStorageTarget(StorageTarget.BOTH)
            setRecordingFolderUri(tree)
            setDriveFolderUri("content://com.google.android.apps.docs.storage/tree/driveroot".toUri())
        }
        SyncSweepWorker.copierFactory = { copier }
        listOf(KEPT, TRASHED).forEach {
            RecordingCatalog.recordLocal(context, it, DocumentsContract.buildDocumentUriUsingTree(tree, it), 40_000L, 1_000L, RecordingOrigin.RECORDED)
        }
    }

    @After
    fun tearDown() {
        unmockkAll()
        SyncSweepWorker.copierFactory = null
    }

    private fun sweep() = runBlocking { TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork() }

    @Test
    fun `a call being moved to the trash, and its details file, are not uploaded`() = runBlocking {
        TranscriptDatabase.get(context).trashDao().put(entry(TRASHED))

        sweep()

        assertEquals(listOf(KEPT), copier.copies.filter { it.endsWith(".m4a") })
        assertEquals("the trashed call's details file stays too", emptyList<String>(), copier.copies.filter { it.startsWith(TRASHED.substringBeforeLast('.')) })
    }

    @Test
    fun `with nothing in the trash both calls are uploaded, as before`() {
        sweep()

        assertEquals(setOf(KEPT, TRASHED), copier.copies.filter { it.endsWith(".m4a") }.toSet())
    }

    @Test
    fun `an unreadable trash uploads nothing this run`() {
        mockkObject(TrashedKeys)
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns null

        sweep()

        assertEquals(emptyList<String>(), copier.copies)
    }

    companion object {
        const val SOURCE = "com.baba.callvault.test.trashsweepsource"
        const val KEPT = "20261210_101010.000+0200_in_0501111111.m4a"
        const val TRASHED = "20261210_111010.000+0200_in_0502222222.m4a"
        val FILES = listOf(KEPT, TRASHED, "20261210_111010.000+0200_in_0502222222.json")
    }
}
