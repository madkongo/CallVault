/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.export

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.LibraryText
import com.baba.callvault.data.transcripts.TagRepository
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.summary.CallSummary
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-085 (G11-A §2.5): Save writes the page's part, never the private note by surprise. Summaries Save = the summary only
 * (JSON `"segments": []`); a Transcripts Save and the reading view's export = transcript + summary, the note and tags only
 * when ticked; the sidecar beside the audio = everything. Before G11-A every save carried the note and the tags.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportPartsTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261127_131313.000+0200_in_0501111111.ogg"
    private val labels = ExportLabels("Summary", "Notes", "Transcript", "Key points", "Decisions", "Action items", "Key facts", "Language", "Model")
    private val full = ExportDocument(
        title = "t", segments = listOf(TranscriptSegmentEntry(displayName = name, startMs = 0, endMs = 1000, text = "hello there")),
        speakerNames = null, summary = CallSummary("intent", "the summary", emptyList(), emptyList(), emptyList(), emptyList()),
        note = "my private note", tags = listOf("secret-tag"), language = "en", model = "m",
    )

    @After
    fun tearDown() = runBlocking {
        RecordingExtrasRepository.saveNote(context, name, "")
        TagRepository.remove(context, name, "secret-tag")
        TranscriptDatabase.get(context).transcriptDao().deleteFor(name)
    }

    @Test
    fun `a Summaries save carries the summary only, and JSON has empty segments`() {
        val doc = ExportParts.SUMMARY_ONLY.applyTo(full)
        val json = TranscriptExport.render(TranscriptFormat.JSON, doc, labels)
        assertTrue(json.replace(" ", "").contains("\"segments\":[]"))
        assertFalse(json.contains("my private note"))
        assertFalse(json.contains("secret-tag"))
        assertTrue(json.contains("the summary"))
    }

    @Test
    fun `a Transcripts save leaves the note and tags out unless ticked`() {
        val md = TranscriptExport.render(TranscriptFormat.MARKDOWN, ExportParts.forTranscriptPage(false).applyTo(full), labels)
        assertFalse(md.contains("my private note"))
        assertFalse(md.contains("secret-tag"))
        assertTrue(md.contains("hello there"))
        assertTrue(md.contains("the summary"))
        val ticked = TranscriptExport.render(TranscriptFormat.MARKDOWN, ExportParts.forTranscriptPage(true).applyTo(full), labels)
        assertTrue(ticked.contains("my private note"))
    }

    @Test
    fun `the sidecar carries everything`() {
        assertEquals(full, ExportParts.ALL.applyTo(full))
    }

    @Test
    fun `through the library read - the default page save has no note, and a summary-only save of no summary is nothing`() = runBlocking {
        val db = TranscriptDatabase.get(context)
        db.transcriptDao().upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, updatedAt = 1L))
        db.transcriptDao().insertSegments(listOf(TranscriptSegmentEntry(displayName = name, startMs = 0, endMs = 1000, text = "hello there")))
        RecordingExtrasRepository.saveNote(context, name, "my private note")
        val page = LibraryText.exportDocument(context, name, "t", null, ExportParts.forTranscriptPage(false))!!
        assertNull(page.note)
        assertEquals(emptyList<String>(), page.tags)
        assertEquals("my private note", LibraryText.exportDocument(context, name, "t", null)!!.note)
        assertNull(LibraryText.exportDocument(context, name, "t", null, ExportParts.SUMMARY_ONLY))
        assertTrue(LibraryText.hasNoteOrTags(context, name))
    }
}
