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
import com.baba.callvault.data.recordings.DrivePresencePass.Network
import com.baba.callvault.data.recordings.FakePresenceCopier.Answer
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.storage.DriveCopyProtocol.Presence
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-029 (BabApps #431): a Drive copy judged gone never cascades the call's data away; a Drive-only call has its transcript, note,
 * star and tags parked ([ForgottenRecordings.park]). Kept through G16-B (BabApps #446), which moved the check into
 * [DrivePresencePass]: these now run the real pass with a fake `:drive` copier (the listing and the opens are the copier's, M11).
 *
 * Changed on purpose by G16-B: a call that still has its device copy no longer loses its Drive reference on ONE listed GONE (design
 * §3.1, r3 N1: the first reading is noted and the reference kept; DriveGoneMarkTest pins the rest). On a blind pass it loses only the
 * reference, as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveRepairParksTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val copier = FakePresenceCopier()
    private val driveOnly = "20240101_101010.000+0200_in_0501111111.ogg"
    private val stillThere = "20240102_101010.000+0200_in_0502222222.ogg"

    private fun driveUri(name: String) = "content://drive.test/tree/root/document/$name"

    private fun pass() = DrivePresencePass(context, copier.factory(), network = { Network(true, true) }, inCall = { false }, now = { 1_000_000L })

    @Before
    fun setUp(): Unit = runBlocking {
        AppPreferences(context).setDriveFolderUri("content://drive.test/tree/root".toUri())
        AppPreferences(context).setRecordingFolderUri(null)
        DrivePresenceStamps.clearForTest(context)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        dao.upsert(RecordingEntry(driveOnly, driveUri = driveUri(driveOnly), driveSizeBytes = 900L, lastModified = 5L, origin = RecordingOrigin.RECORDED))
        dao.upsert(RecordingEntry(stillThere, driveUri = driveUri(stillThere), driveSizeBytes = 900L, lastModified = 5L, origin = RecordingOrigin.RECORDED))
        tdb.noteDao().upsertNote(RecordingNoteEntry(driveOnly, "ring back Friday", 1L))
        tdb.favouriteDao().add(driveOnly)
        copier.listing = listOf(stillThere)
        copier.defaultAnswer = Answer.Of(Presence.GONE)
    }

    @After
    fun tearDown(): Unit = runBlocking {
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
        pass().run()

        assertNull("the row is forgotten", dao.findByName(driveOnly))
        val parked = ForgottenRecordings.all(context).single()
        assertEquals(driveOnly, parked.name)
        assertEquals("the note went with the key, not into the bin", "ring back Friday", tdb.noteDao().note(parked.key)?.text)
        assertTrue("so did the star", tdb.favouriteDao().isFavourite(parked.key))
        assertNull("nothing is left under the old name for another file to pick up", tdb.noteDao().note(driveOnly))
        assertNotNull("a copy still listed is untouched", dao.findByName(stillThere))
        assertEquals("a listed copy is never opened", listOf(driveUri(driveOnly)), copier.presenceCalls())
    }

    @Test
    fun `a provider still loading the folder is no listing - nothing is opened, judged or forgotten`() = runBlocking {
        copier.loading = true

        val r = pass().run()

        assertEquals(0, r.gone)
        assertEquals("no blind open-checks", emptyList<String>(), copier.presenceCalls())
        assertNotNull(dao.findByName(driveOnly))
        assertEquals("ring back Friday", tdb.noteDao().note(driveOnly)?.text)
        assertTrue(ForgottenRecordings.all(context).isEmpty())
    }

    @Test
    fun `a gone Drive-only call with no data is just forgotten`() = runBlocking {
        TranscriptCascade.deleteFor(context, listOf(driveOnly), CascadeReason.USER_DELETE)

        pass().run()

        assertNull(dao.findByName(driveOnly))
        assertTrue(ForgottenRecordings.all(context).isEmpty())
    }

    @Test
    fun `a call that still has its device copy keeps its Drive reference on one listed GONE, and loses only the reference on a blind one`() = runBlocking {
        dao.upsert(RecordingEntry(driveOnly, localUri = "content://dev/$driveOnly", driveUri = driveUri(driveOnly), localSizeBytes = 900L, driveSizeBytes = 900L, lastModified = 5L, origin = RecordingOrigin.RECORDED))

        pass().run()
        assertEquals("one listed reading proves nothing (r3 N1)", driveUri(driveOnly), dao.findByName(driveOnly)!!.driveUri)

        copier.listing = emptyList()
        pass().run()

        val row = dao.findByName(driveOnly)!!
        assertNull(row.driveUri)
        assertEquals("content://dev/$driveOnly", row.localUri)
        assertEquals("ring back Friday", tdb.noteDao().note(driveOnly)?.text)
        assertTrue(ForgottenRecordings.all(context).isEmpty())
    }
}
