/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #258 (#431): the drain finishes a recent pending delete and drops an old one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingDeleterDrainTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val lost = "20240102_101010.000+0200_in_0502222222.ogg"

    @After
    fun tearDown(): Unit = runBlocking {
        TranscriptCascade.deleteFor(context, listOf(lost), CascadeReason.USER_DELETE)
        RecordingDatabase.get(context).pendingUserDeleteDao().clear(listOf(lost))
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    @Test
    fun `the drain drops an old tap without deleting anything`() = runBlocking {
        val old = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000
        dao.upsert(RecordingEntry(lost, localUri = "content://dev/$lost", localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        tdb.noteDao().upsertNote(RecordingNoteEntry(lost, "kept", 1L))
        RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(listOf(PendingUserDeleteEntry(lost, old)))

        RecordingDeleter.drain(context)

        assertEquals("an old tap is only dropped from the list", "kept", tdb.noteDao().note(lost)?.text)
        assertEquals(emptySet<String>(), RecordingDeleter.pendingNames(context))
    }

    @Test
    fun `the drain completes a recent tap whose file is already gone`() = runBlocking {
        // A provider that ANSWERS "no such document" (a bare unknown authority would be UNKNOWN, which is kept: see DeleteUnknownTest).
        TwoFoldersProvider.reset()
        org.robolectric.Robolectric.setupContentProvider(TwoFoldersProvider::class.java, "drain.gone")
        dao.upsert(RecordingEntry(lost, localUri = "content://drain.gone/tree/dev/document/dev%2F$lost", localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        tdb.noteDao().upsertNote(RecordingNoteEntry(lost, "kept", 1L))
        RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(listOf(PendingUserDeleteEntry(lost, System.currentTimeMillis())))

        RecordingDeleter.drain(context)

        assertEquals(null, tdb.noteDao().note(lost))
        assertEquals(null, dao.findByName(lost))
        assertEquals(emptySet<String>(), RecordingDeleter.pendingNames(context))
    }

    @Test
    fun `701 an interrupted delete that is dropped or finished later says which`() = runBlocking {
        val pending = RecordingDatabase.get(context).pendingUserDeleteDao()
        pending.insertAll(listOf(PendingUserDeleteEntry(lost, System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000)))
        RecordingDeleter.drain(context)
        val dropped = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().lines().filter { "an unfinished delete was dropped" in it }
        assertEquals("$dropped", 1, dropped.size)
        assertEquals(dropped.single(), true, "count=1 why=TOO_OLD" in dropped.single() && dropped.single().endsWith("stamp=20240102101010000.ogg"))

        TwoFoldersProvider.reset()
        org.robolectric.Robolectric.setupContentProvider(TwoFoldersProvider::class.java, "drain.gone")
        dao.upsert(RecordingEntry(lost, localUri = "content://drain.gone/tree/dev/document/dev%2F$lost", localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        pending.insertAll(listOf(PendingUserDeleteEntry(lost, System.currentTimeMillis())))
        RecordingDeleter.drain(context)
        val finished = (com.baba.callvault.system.diagnostics.CallDecisionJournal.readForReport(context).orEmpty().lines() + com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().lines()).filter { "deleted for good:" in it }.distinct()
        assertEquals("$finished", true, finished.isNotEmpty() && finished.all { "by=UNFINISHED" in it })
    }

    @Test
    fun `701 an unfinished delete that fails the same way at every rescan is told once, and its success is told`() = runBlocking {
        TwoFoldersProvider.reset()
        org.robolectric.Robolectric.setupContentProvider(TwoFoldersProvider::class.java, "drain.gone")
        TwoFoldersProvider.files += "dev/$lost"
        TwoFoldersProvider.refuse += "dev/$lost"
        dao.upsert(RecordingEntry(lost, localUri = "content://drain.gone/tree/dev/document/dev%2F$lost", localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        val pending = RecordingDatabase.get(context).pendingUserDeleteDao()
        fun told() = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().lines().filter { "by=UNFINISHED" in it }
        repeat(3) {
            pending.insertAll(listOf(PendingUserDeleteEntry(lost, System.currentTimeMillis())))
            RecordingDeleter.drain(context)
        }
        assertEquals("${told()}", 1, told().size)
        assertEquals(told().single(), true, "copies_deleted=0 copies_kept=1" in told().single())
        TwoFoldersProvider.refuse.clear()
        pending.insertAll(listOf(PendingUserDeleteEntry(lost, System.currentTimeMillis())))
        RecordingDeleter.drain(context)
        assertEquals("${told()}", 2, told().size)
        assertEquals(told().last(), true, "copies_deleted=1 copies_kept=0" in told().last())
    }
}
