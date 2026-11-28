/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.TranscriptionInFlight
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A call a rescan forgets keeps its transcript and notes, but under a key no file name can ever equal: a new file that
 * reuses the name gets nothing. They come back only on the user's tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForgottenRecordingsTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val name = "forgot-old.ogg"
    private val newName = "forgot-new.ogg"
    private val print = FileFingerprint(900L, 5L, "h").encode()

    private fun notes() = TranscriptDatabase.get(context).noteDao()

    @Before
    fun clean() = runBlocking {
        RecordingCatalog.removeName(context, name, CascadeReason.USER_DELETE)
        RecordingCatalog.removeName(context, newName, CascadeReason.USER_DELETE)
        ForgottenRecordings.all(context).forEach { ForgottenRecordings.remove(context, it.key) }
    }

    @After
    fun release() = TranscriptionInFlight.releaseAll()

    private suspend fun seedRow(): com.baba.callvault.data.recordings.db.RecordingEntry {
        RecordingCatalog.recordLocal(context, name, "content://dev/$name".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)
        notes().upsertNote(RecordingNoteEntry(name, "ring back Friday", 1L))
        return com.baba.callvault.data.recordings.db.RecordingEntry(name, localUri = "content://dev/$name", localSizeBytes = 900L, lastModified = 5L, fingerprint = print, origin = RecordingOrigin.RECORDED)
    }

    @Test
    fun `parking moves the data to a key no file name equals and remembers what the file was`() = runBlocking {
        val record = ForgottenRecordings.park(context, seedRow())!!

        assertNotEquals(name, record.key)
        assertNull("a new file of this name gets nothing", notes().note(name))
        assertEquals("ring back Friday", notes().note(record.key)?.text)
        assertEquals(listOf(record), ForgottenRecordings.all(context))
        assertEquals(name, record.name)
        assertEquals(900L, record.size)
        assertEquals(print, record.fingerprint)
    }

    @Test
    fun `a call with no data leaves no record`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, "content://dev/$name".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)

        val record = ForgottenRecordings.park(context, com.baba.callvault.data.recordings.db.RecordingEntry(name, localUri = "content://dev/$name", origin = RecordingOrigin.RECORDED))

        assertNull(record)
        assertEquals(emptyList<Forgotten>(), ForgottenRecordings.all(context))
    }

    @Test
    fun `parking twice does not park nothing over the first`() = runBlocking {
        val row = seedRow()
        val first = ForgottenRecordings.park(context, row)!!

        assertNull(ForgottenRecordings.park(context, row))
        assertEquals(listOf(first), ForgottenRecordings.all(context))
    }

    @Test
    fun `a tap attaches the data to the new file and the record is spent`() = runBlocking {
        val record = ForgottenRecordings.park(context, seedRow())!!
        RecordingCatalog.recordLocal(context, newName, "content://dev/$newName".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)

        val result = ForgottenRecordings.attach(context, record.key, newName)

        assertEquals(ForgottenRecordings.AttachResult.ATTACHED, result)
        assertEquals("ring back Friday", notes().note(newName)?.text)
        assertEquals(emptyList<Forgotten>(), ForgottenRecordings.all(context))
    }

    @Test
    fun `attaching to a file that is not catalogued is refused and nothing moves`() = runBlocking {
        val record = ForgottenRecordings.park(context, seedRow())!!

        assertEquals(ForgottenRecordings.AttachResult.REFUSED_RECORD_GONE, ForgottenRecordings.attach(context, record.key, newName))
        assertNotNull(notes().note(record.key))
        assertEquals(1, ForgottenRecordings.all(context).size)
    }

    @Test
    fun `attaching to a file that already has its own data is refused`() = runBlocking {
        val record = ForgottenRecordings.park(context, seedRow())!!
        RecordingCatalog.recordLocal(context, newName, "content://dev/$newName".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)
        notes().upsertNote(RecordingNoteEntry(newName, "its own", 1L))

        assertEquals(ForgottenRecordings.AttachResult.REFUSED_HAS_DATA, ForgottenRecordings.attach(context, record.key, newName))
        assertEquals("its own", notes().note(newName)?.text)
    }

    @Test
    fun `attaching is refused while the file is being transcribed`() = runBlocking {
        val record = ForgottenRecordings.park(context, seedRow())!!
        RecordingCatalog.recordLocal(context, newName, "content://dev/$newName".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)
        TranscriptionInFlight.claim(newName)

        assertEquals(ForgottenRecordings.AttachResult.REFUSED_TRANSCRIBING, ForgottenRecordings.attach(context, record.key, newName))
    }

    @Test
    fun `a rescan forgetting a row sets its data aside, so a new file of the same name starts empty`() = runBlocking {
        val row = seedRow()

        DeviceFolderRescan.forgetRows(context, listOf(row), setOf("content://dev/$name"))
        RecordingCatalog.recordLocal(context, name, "content://dev/$name".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)

        assertNull("the reused name shows nothing of the old call", notes().note(name))
        assertEquals(1, ForgottenRecordings.all(context).size)
        assertEquals("ring back Friday", notes().note(ForgottenRecordings.all(context).single().key)?.text)
    }

    @After
    fun restoreMover() {
        ForgottenRecordings.mover = com.baba.callvault.data.transcripts.TranscriptRekey::rename
    }

    @Test
    fun `a row whose data could not be set aside is kept, not forgotten, so the data never sits under a reusable name`() = runBlocking {
        val row = seedRow()
        ForgottenRecordings.mover = { _, _, _ -> false }

        DeviceFolderRescan.forgetRows(context, listOf(row), setOf("content://dev/$name"))

        assertEquals("the row stays for the next rescan", name, RecordingCatalog.all(context).single { it.displayName == name }.displayName)
        assertEquals("ring back Friday", notes().note(name)?.text)
        assertEquals(emptyList<Forgotten>(), ForgottenRecordings.all(context))
    }

    @Test
    fun `a row with no data at all is simply forgotten`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, "content://dev/$name".toUri(), 900L, 5L, origin = RecordingOrigin.RECORDED)
        val row = com.baba.callvault.data.recordings.db.RecordingEntry(name, localUri = "content://dev/$name", localSizeBytes = 900L, origin = RecordingOrigin.RECORDED)

        DeviceFolderRescan.forgetRows(context, listOf(row), setOf("content://dev/$name"))

        assertNull(RecordingCatalog.all(context).firstOrNull { it.displayName == name })
    }

    @Test
    fun `the notification opens the recording's own card, it never attaches by itself`() {
        val intent = ForgottenAttachNotifier.openIntent(context, "some call.ogg")

        assertEquals("some call.ogg", intent.getStringExtra(com.baba.callvault.ui.navigation.OpenRecordingRequest.EXTRA))
        assertEquals(com.baba.callvault.MainActivity::class.java.name, intent.component?.className)
    }
}
