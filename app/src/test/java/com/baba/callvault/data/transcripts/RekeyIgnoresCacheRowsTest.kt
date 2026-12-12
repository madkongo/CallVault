/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.ForgottenRecordings
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.RecordingLabelEntry
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.RecordingWaveformEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-005 (BabApps #247/#431): a label and a waveform are caches the app rebuilds, so they are not "data of its own".
 * Before, every catalogued file had a label row, so attaching a forgotten call's transcript to its renamed file was always
 * refused as "the file already has data of its own".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RekeyIgnoresCacheRowsTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = TranscriptDatabase.get(context)
    private val from = "cache-old.ogg"
    private val to = "cache-new.ogg"

    @After
    fun tearDown(): Unit = runBlocking {
        listOf(from, to).forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        ForgottenRecordings.all(context).forEach { ForgottenRecordings.remove(context, it.key) }
    }

    private suspend fun giveData(name: String) {
        db.transcriptDao().upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, modelId = "m"))
        db.favouriteDao().add(name)
    }

    private suspend fun giveCaches(name: String) {
        db.labelDao().upsertAll(listOf(RecordingLabelEntry(name, "Dan, 1 Sep", null)))
        db.noteDao().upsertWaveform(RecordingWaveformEntry(name, "1,2,3", 1L))
    }

    @Test
    fun `a target that only has a label and a waveform is not refused, and its caches are dropped`() = runBlocking {
        giveData(from)
        giveCaches(to)

        val moved = TranscriptRekey.rename(context, from, to)

        assertTrue("the transcript moved", moved)
        assertNotNull(db.transcriptDao().findTranscript(to))
        assertTrue(db.favouriteDao().isFavourite(to))
        assertTrue("the target's own label was a cache and is gone", db.labelDao().all().none { it.displayName == to })
        assertNull(db.noteDao().waveform(to))
    }

    @Test
    fun `a target that has a note of its own is still refused and nothing changes`() = runBlocking {
        giveData(from)
        db.noteDao().upsertNote(RecordingNoteEntry(to, "mine", 1L))
        giveCaches(to)

        val moved = TranscriptRekey.rename(context, from, to)

        assertFalse(moved)
        assertNotNull("the data stayed under the old name", db.transcriptDao().findTranscript(from))
        assertEquals("mine", db.noteDao().note(to)?.text)
        assertEquals("the target's caches were not touched by a refusal", "1,2,3", db.noteDao().waveform(to))
    }

    @Test
    fun `having only caches counts as no data for a forgotten call to be parked`() = runBlocking {
        giveCaches(from)

        assertFalse(TranscriptRekey.hasData(context, from))
    }

    @Test
    fun `the transcribe-again backup follows the rename`() = runBlocking {
        giveData(from)
        TranscribeAgainBackup.save(context, TranscriptEntry(from, TranscriptState.DONE, modelId = "kept-model", language = "he", updatedAt = 9L))

        assertTrue(TranscriptRekey.rename(context, from, to))

        assertNull(TranscribeAgainBackup.peek(context, from))
        assertEquals("kept-model", TranscribeAgainBackup.peek(context, to)?.modelId)
        TranscribeAgainBackup.clear(context, to)
    }

    @Test
    fun `attaching a forgotten call to its renamed file works although the file has a label and a waveform`() = runBlocking {
        // The real sequence: a call is forgotten (parked), its file reappears under a new name and is catalogued, the list
        // gives it a label, and the user taps Attach.
        val entry = RecordingEntry(from, localUri = "content://dev/$from", localSizeBytes = 100L, lastModified = 5L, origin = RecordingOrigin.RECORDED)
        RecordingCatalog.recordLocal(context, from, "content://dev/$from".toUri(), 100L, 5L, origin = RecordingOrigin.RECORDED)
        giveData(from)
        val parked = ForgottenRecordings.park(context, entry)!!
        RecordingCatalog.recordLocal(context, to, "content://dev/$to".toUri(), 100L, 5L, origin = RecordingOrigin.RECORDED)
        giveCaches(to)

        val result = ForgottenRecordings.attach(context, parked.key, to)

        assertEquals(ForgottenRecordings.AttachResult.ATTACHED, result)
        assertNotNull(db.transcriptDao().findTranscript(to))
        assertTrue(db.favouriteDao().isFavourite(to))
        RecordingCatalog.removeName(context, from, CascadeReason.USER_DELETE)
        RecordingCatalog.removeName(context, to, CascadeReason.USER_DELETE)
    }
}
