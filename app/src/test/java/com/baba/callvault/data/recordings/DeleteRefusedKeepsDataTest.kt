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
import android.net.Uri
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
 * N2-064 / BabApps #188 part 3 (BabApps #431), through the app's own delete entry point
 * ([RecordingsRepository.deleteRecording]): a copy the provider refuses must not cost the recording its row, star and
 * transcript while the file is still there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeleteRefusedKeepsDataTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val authority = "two.folders.refused"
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
        tdb.noteDao().upsertNote(RecordingNoteEntry(a, "note for $a", 1L))
        tdb.favouriteDao().add(a)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        TranscriptCascade.deleteFor(context, listOf(a), CascadeReason.USER_DELETE)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    private fun item() = RecordingItem(
        uri = uri("dev", a), displayName = a, sizeBytes = 100L, lastModified = 1_000L, direction = null,
        displayDate = null, startedAtMillis = null, number = null,
    )

    @Test
    fun `a refused Drive copy keeps the row, the star and the note`() = runBlocking {
        TwoFoldersProvider.refuse += "drive/$a" // the Drive provider will not delete its copy

        RecordingsRepository.deleteRecording(context, item())

        assertTrue("the Drive file is still there", "drive/$a" in TwoFoldersProvider.files)
        assertNotNull("so its row stays, with the Drive copy", dao.findByName(a))
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
        assertTrue(tdb.favouriteDao().isFavourite(a))
    }
}
