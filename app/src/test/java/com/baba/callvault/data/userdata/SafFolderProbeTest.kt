/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** BabApps #431 round 5: the REAL probe against a fake provider. A provider glitch is TRANSIENT; only "no such document" is gone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SafFolderProbeTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    class ProbeProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? {
            return when (mode) {
                "throw" -> throw IllegalStateException("provider glitch")
                "missing" -> throw java.io.FileNotFoundException("gone")
                "empty" -> MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID))
                "null" -> null
                else -> MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)).apply { addRow(arrayOf("root")) }
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
        companion object { @Volatile var mode = "ok" }
    }

    private lateinit var context: Context
    private val authority = "probe.docs"
    private val folder = Uri.parse("content://probe.docs/tree/root")
    private fun probe(granted: Boolean = true, online: Boolean = true) = SafFolderProbe(context, { granted }, { online })

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Robolectric.setupContentProvider(ProbeProvider::class.java, authority)
        ProbeProvider.mode = "ok"
    }

    @Test fun `a healthy folder is not a persistent cause`() = assertFalse(probe().persistentCause(folder))

    @Test fun `a provider that throws is transient, not gone`() { ProbeProvider.mode = "throw"; assertFalse(probe().persistentCause(folder)) }

    @Test fun `a provider that gives no answer is transient`() { ProbeProvider.mode = "null"; assertFalse(probe().persistentCause(folder)) }

    @Test fun `a provider that says the document is missing is persistent`() { ProbeProvider.mode = "missing"; assertTrue(probe().persistentCause(folder)) }

    @Test fun `a provider that answers with no rows is persistent`() { ProbeProvider.mode = "empty"; assertTrue(probe().persistentCause(folder)) }

    @Test fun `with no validated network a not-found answer from a cloud provider is transient`() {
        ProbeProvider.mode = "missing"
        assertFalse(probe(online = false).persistentCause(folder))
        ProbeProvider.mode = "empty"
        assertFalse(probe(online = false).persistentCause(folder))
    }

    @Test fun `a lost grant is persistent without asking the provider`() { ProbeProvider.mode = "throw"; assertTrue(probe(granted = false).persistentCause(folder)) }

    @Test
    fun `a throwing provider through the drain gives no card and no notice`() = runBlocking {
        val io = FakeSidecarFolderIo()
        UserSidecar.ioFactory = { io }
        val drive = "content://probe.docs/tree/root"
        AppPreferences(context).setDriveFolderUri(Uri.parse(drive))
        AppPreferences(context).setRecordingFolderUri(null)
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val tdb = TranscriptDatabase.get(context)
        val x = "20250112_101010.000+0200_in_0501111119.ogg"
        UserDataReconciler.enqueue(context, listOf(x))
        io.failFolders += drive
        ProbeProvider.mode = "throw"

        UserDataReconciler.drain(context, io, probe = probe(), now = 5_000_000_000_000L)

        assertTrue(FolderHealth.paused(context, 5_000_000_000_000L).isEmpty())
        assertNull(shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(FolderPausedNotice.NOTIFICATION_ID))
        tdb.userSyncDao().deleteFor(x)
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        AppPreferences(context).setDriveFolderUri(null)
        tdb.folderStateDao().allHealth().forEach { tdb.folderStateDao().deleteHealth(it.folderUri) }
    }
}
