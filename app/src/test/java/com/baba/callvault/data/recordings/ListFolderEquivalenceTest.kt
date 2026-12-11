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
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.testing.IsolatedDbRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §3.2 (#381, BabApps #446), `ListFolderEquivalenceTest`: a folder walk is ONE provider query ([SafHelper.listFolder]), where the
 * DocumentFile walk asked the provider again for every property of every file. Each row of table T11 keeps today's meaning:
 *
 * | Today (DocumentFile) | New |
 * |---|---|
 * | `isFile` (mime not a directory, not empty) | from the listing's mime |
 * | `isAudio` (extension, else `audio/` mime) | same |
 * | `exists()` | it is a row of the listing |
 * | `canRead()` (grant plus a non-empty mime) | the grant allowed the listing; mime checked |
 * | `length() > 0` (null read as 0) | `size != null && size > 0` |
 *
 * plus (r3 N3) a name for which `RecordingNames.isNeverARecording` is true (a dot-name, a `.cvpart`) is dropped by `listFolder` itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ListFolderEquivalenceTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    /** One folder: [rows] (name, mime, size, modified); every query counted; [nullCursor] / [throwOnList] for the failure rows. */
    class Provider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
            queries++
            val cols = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val c = MatrixCursor(cols)
            if (uri.path!!.endsWith("/children")) {
                if (throwOnList) throw IllegalStateException("provider glitch")
                if (nullCursor) return null
                rows.forEach { r -> c.addRow(cols.map { col -> value(col, r) }.toTypedArray()) }
            } else {
                val id = DocumentsContract.getDocumentId(uri)
                rows.firstOrNull { it.name == id }?.let { r -> c.addRow(cols.map { col -> value(col, r) }.toTypedArray()) }
                    ?: if (id == "root") c.addRow(cols.map { col -> value(col, Row("root", DocumentsContract.Document.MIME_TYPE_DIR, null, null)) }.toTypedArray()) else Unit
            }
            return c
        }
        private fun value(col: String, r: Row): Any? = when (col) {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME -> r.name
            DocumentsContract.Document.COLUMN_MIME_TYPE -> r.mime
            DocumentsContract.Document.COLUMN_SIZE -> r.size
            DocumentsContract.Document.COLUMN_LAST_MODIFIED -> r.modified
            DocumentsContract.Document.COLUMN_FLAGS -> 0
            else -> null
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
        companion object {
            var rows: List<Row> = emptyList()
            var queries = 0
            var nullCursor = false
            var throwOnList = false
        }
    }

    data class Row(val name: String, val mime: String?, val size: Long?, val modified: Long?)

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val folder = "content://listfolder.test/tree/root".toUri()

    private val ogg = "20260101_101010.000+0200_in_0501111111.ogg"
    private val octet = "20260102_101010.000+0200_in_0502222222.m4a"
    private val audioByMime = "voice note"
    private val text = "readme.txt"
    private val dir = "sub"
    private val noMime = "20260103_101010.000+0200_in_0503333333.ogg"
    private val noSize = "20260104_101010.000+0200_in_0504444444.ogg"
    private val empty = "20260105_101010.000+0200_in_0505555555.ogg"
    private val hidden = ".nomedia"
    private val staging = ".20260106_101010.000+0200_in_0506666666.cvpart.ogg"

    @Before
    fun setUp() {
        Robolectric.setupContentProvider(Provider::class.java, "listfolder.test")
        Provider.queries = 0
        Provider.nullCursor = false
        Provider.throwOnList = false
        Provider.rows = listOf(
            Row(ogg, "audio/ogg", 100L, 5_000L),
            Row(octet, "application/octet-stream", 200L, 6_000L),
            Row(audioByMime, "audio/mpeg", 300L, null),
            Row(text, "text/plain", 50L, 1L),
            Row(dir, DocumentsContract.Document.MIME_TYPE_DIR, null, 1L),
            Row(noMime, null, 100L, 1L),
            Row(noSize, "audio/ogg", null, 1L),
            Row(empty, "audio/ogg", 0L, 1L),
            Row(hidden, "audio/ogg", 10L, 1L),
            Row(staging, "audio/ogg", 10L, 1L),
        )
    }

    @Test
    fun `T11 - the walk keeps exactly today's recordings, in one provider query`() {
        val listed = RecordingsRepository.enumerateFolderOrNull(context, folder)

        assertNotNull(listed)
        assertEquals("one query for the whole folder", 1, Provider.queries)
        assertEquals(setOf(ogg, octet, audioByMime), listed!!.map { it.displayName }.toSet())
        val first = listed.single { it.displayName == ogg }
        assertEquals(100L, first.sizeBytes)
        assertEquals(5_000L, first.lastModified)
        assertEquals("an unknown modified time reads as 0, as DocumentFile's did", 0L, listed.single { it.displayName == audioByMime }.lastModified)
        assertEquals(DocumentsContract.buildDocumentUriUsingTree(folder, ogg), first.uri)
    }

    @Test
    fun `the empty-on-failure walk is the same set, also in one query`() {
        val listed = RecordingsRepository.enumerateFolder(context, folder)

        assertEquals(1, Provider.queries)
        assertEquals(setOf(ogg, octet, audioByMime), listed.map { it.displayName }.toSet())
    }

    @Test
    fun `listFolder itself drops a dot-name and a staging name, and keeps the rest with their columns`() {
        val listing = SafHelper.listFolder(context, folder)!!

        val names = listing.entries.map { it.name }.toSet()
        assertTrue(hidden !in names && staging !in names)
        assertTrue(dir in names && text in names)
        val e = listing.entries.single { it.name == noSize }
        assertNull("an unknown size stays unknown", e.size)
        assertEquals("audio/ogg", e.mime)
        assertEquals(1, Provider.queries)
    }

    @Test
    fun `no cursor or a throwing provider is unknown, never an empty folder`() {
        Provider.nullCursor = true
        assertNull(SafHelper.listFolder(context, folder))
        assertNull(RecordingsRepository.enumerateFolderOrNull(context, folder))
        assertTrue(RecordingsRepository.enumerateFolder(context, folder).isEmpty())

        Provider.nullCursor = false
        Provider.throwOnList = true
        assertNull(SafHelper.listFolder(context, folder))
        assertNull(RecordingsRepository.enumerateFolderOrNull(context, folder))
    }
}
