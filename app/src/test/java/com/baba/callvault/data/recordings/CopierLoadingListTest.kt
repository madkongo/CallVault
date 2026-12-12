/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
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
import com.baba.callvault.data.recordings.DrivePresencePass.Network
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.DriveCopier
import com.baba.callvault.system.storage.DriveCopyClient
import com.baba.callvault.system.storage.DriveCopyHandler
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16-B round 2, L3 (BabApps #446): end to end, a Drive folder that the provider is still loading reaches the presence pass as NO
 * listing. A real provider cursor flagged EXTRA_LOADING goes through the copier's own list code ([DriveCopyHandler.listFolderReply],
 * the part of MSG_LIST after the folder check) and its K_LOADING mapping; the pass then opens nothing and judges nothing. If the mapping
 * broke, the pass would read "no answer" and go blind (up to 25 opens).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CopierLoadingListTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    class LoadingProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
            val cols = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val c = MatrixCursor(cols)
            if (uri.path!!.endsWith("/children")) {
                c.addRow(cols.map { if (it == DocumentsContract.Document.COLUMN_DISPLAY_NAME || it == DocumentsContract.Document.COLUMN_DOCUMENT_ID) "partial.ogg" else null }.toTypedArray())
                c.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            }
            return c
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val folder = "content://loading.test/tree/root".toUri()
    private val name = "20260101_101010.000+0200_in_0501111111.ogg"
    private val opens = ArrayList<String>()

    /** The copier, with its real list code over the loading provider (short wait); every open is recorded. */
    private val copier: () -> DriveCopier = {
        object : DriveCopier {
            override val where = "copier list code"
            override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome = when (what) {
                DriveCopyProtocol.MSG_LIST -> DriveCopyClient.Outcome.Reply(DriveCopyHandler.listFolderReply(context, folder, loadingWaitMs = 50L, now = { System.nanoTime() / 1_000_000 }) {})
                else -> { opens += what.toString(); DriveCopyClient.Outcome.Reply(DriveCopyProtocol.presenceReply(DriveCopyProtocol.Presence.GONE)) }
            }
            override fun close() = Unit
        }
    }

    @Before
    fun setUp(): Unit = runBlocking {
        Robolectric.setupContentProvider(LoadingProvider::class.java, "loading.test")
        DrivePresenceStamps.clearForTest(context)
        AppPreferences(context).setDriveFolderUri(folder)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        dao.upsert(RecordingEntry(name, driveUri = "$folder/document/$name", driveSizeBytes = 9L, lastModified = 5L, origin = RecordingOrigin.RECORDED))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        AppPreferences(context).setDriveFolderUri(null)
    }

    @Test
    fun `the copier answers a still-loading folder as loading, and the pass then opens and judges nothing`() = runBlocking {
        val reply = DriveCopyHandler.listFolderReply(context, folder, loadingWaitMs = 50L, now = { System.nanoTime() / 1_000_000 }) {}
        assertTrue("the copier's reply carries K_LOADING", DriveCopyProtocol.isLoadingReply(reply))

        val r = DrivePresencePass(context, copier, network = { Network(true, true) }, inCall = { false }, now = { 1_000L }).run()

        assertEquals(DrivePresencePass.Stop.LOADING, r.stop)
        assertTrue("no blind opens", opens.isEmpty())
        assertNotNull(dao.findByName(name))
    }
}
