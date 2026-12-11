/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.db.PendingUserDeleteEntry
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #258 (#431): the user deleted a call, the process died after the file went and before the data did, and the next
 * rescan read the vanished file as lost and PARKED the data. A pending delete is completed as a user delete instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PendingDeleteRescanTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val deleted = "20240101_101010.000+0200_in_0501111111.ogg"
    private val lost = "20240102_101010.000+0200_in_0502222222.ogg"

    @After
    fun tearDown(): Unit = runBlocking {
        listOf(deleted, lost).forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        ForgottenRecordings.all(context).forEach { TranscriptCascade.deleteFor(context, listOf(it.key), CascadeReason.USER_DELETE); ForgottenRecordings.remove(context, it.key) }
        RecordingDatabase.get(context).pendingUserDeleteDao().clear(listOf(deleted, lost))
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    @Test
    fun `a pending name whose file is gone is completed as a user delete, and a lost one is still parked`() = runBlocking {
        listOf(deleted, lost).forEach { n ->
            dao.upsert(RecordingEntry(n, localUri = "content://dev/$n", localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
            tdb.noteDao().upsertNote(RecordingNoteEntry(n, "note $n", 1L))
        }
        RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(listOf(PendingUserDeleteEntry(deleted, System.currentTimeMillis())))

        DeviceFolderRescan.forgetRows(context, dao.getAll(), setOf("content://dev/$deleted", "content://dev/$lost"))

        assertNull("the data of the call the user deleted is gone, not parked", tdb.noteDao().note(deleted))
        assertEquals("only the lost call was parked", listOf(lost), ForgottenRecordings.all(context).map { it.name })
        assertNull(dao.findByName(deleted))
        assertNull(dao.findByName(lost))
        assertTrue(tdb.noteDao().note(ForgottenRecordings.all(context).single().key) != null)
    }
}
