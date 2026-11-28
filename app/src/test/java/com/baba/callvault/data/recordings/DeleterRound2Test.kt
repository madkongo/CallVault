/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.SafSidecarFolderIo
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #431 round 2: the deleter's failure, its pending record on a retry, and the SAF rename answer (M6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeleterRound2Test {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val authority = "deleter.round2"
    private val a = "20240101_101010.000+0200_in_0501111111.ogg"

    private fun uri(root: String, name: String) = "content://$authority/tree/$root/document/$root%2F$name".toUri()

    @Before
    fun setUp(): Unit = runBlocking {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri("content://$authority/tree/drive".toUri())
        }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        TwoFoldersProvider.files += listOf("dev/$a", "drive/$a")
        dao.upsert(RecordingEntry(a, localUri = uri("dev", a).toString(), driveUri = uri("drive", a).toString(), localSizeBytes = 100L, driveSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        TranscriptDatabase.get(context).noteDao().upsertNote(RecordingNoteEntry(a, "note", 1L))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        TranscriptCascade.deleteFor(context, listOf(a), CascadeReason.USER_DELETE)
        RecordingDatabase.get(context).pendingUserDeleteDao().clear(listOf(a))
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    private fun item() = RecordingItem(uri = uri("dev", a), displayName = a, sizeBytes = 100L, lastModified = 1_000L, direction = null, displayDate = null, startedAtMillis = null, number = null)

    @Test
    fun `a cascade that throws does not crash the caller and leaves the tap on record`() = runBlocking {
        mockkObject(RecordingCatalog)
        coEvery { RecordingCatalog.removeName(any(), any(), any()) } throws IllegalStateException("db is locked")

        RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertTrue("the delete is still pending, to be finished", a in RecordingDeleter.pendingNames(context))
    }

    @Test
    fun `a retry of a surviving copy is on the pending list while it runs`() = runBlocking {
        val seen = mutableListOf<Set<String>>()
        TwoFoldersProvider.onDelete = { seen += runBlocking { RecordingDeleter.pendingNames(context) } }

        RecordingDeleter.deleteCopies(context, listOf(uri("drive", a)))

        assertTrue("pending while the file went: $seen", seen.isNotEmpty() && seen.all { a in it })
        assertEquals(emptySet<String>(), RecordingDeleter.pendingNames(context))
    }

    @Test
    fun `a provider that refuses a rename answers false`() {
        TwoFoldersProvider.files += "dev/x.json"
        TwoFoldersProvider.refuseRename += "dev/x.json"
        val refused = SafSidecarFolderIo(context).rename(uri("dev", "x.json"), "y.json")
        TwoFoldersProvider.refuseRename.clear()
        val ok = SafSidecarFolderIo(context).rename(uri("dev", "x.json"), "y.json")

        assertFalse(refused)
        assertTrue(ok)
    }
}
