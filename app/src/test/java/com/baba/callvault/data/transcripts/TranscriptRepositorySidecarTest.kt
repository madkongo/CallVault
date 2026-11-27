/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import com.baba.callvault.system.interop.FakeSidecarFiles
import com.baba.callvault.system.interop.TranscriptSidecar
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * C112: deleting a summary or a transcript must not leave the deleted text in the `.md` beside the audio. Since G11-A2 the
 * delete is [LibraryTextDeleter]'s transaction and the file is brought in line by its worker pass ([TextSidecarRefresh]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptRepositorySidecarTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val folderUri: Uri = "content://tree/folder".toUri()
    private val files = FakeSidecarFiles()
    private val original = TranscriptSidecar.files
    private val md = "call.md"

    @Before
    fun setUp() = runBlocking<Unit> {
        val db = TranscriptDatabase.get(context)
        db.transcriptDao().upsertTranscript(TranscriptEntry(CALL, TranscriptState.DONE, "m", "en", 0L, null))
        db.transcriptDao().replaceSegments(CALL, listOf(TranscriptSegmentEntry(displayName = CALL, startMs = 0L, endMs = 1000L, text = "hello there", speaker = null)))
        db.summaryDao().upsert(
            CallSummaryEntry(
                displayName = CALL,
                document = """{"intent":"Chasing invoice 4021","summary":"Something was said.","keyPoints":[],"decisions":[],"actionItems":[],"keyFacts":[]}""",
                searchText = "Chasing invoice 4021", model = "m", createdAt = 1L,
            ),
        )
        AppPreferences(context).setRecordingFolderUri(folderUri)
        AppPreferences(context).setWriteTranscriptSidecarEnabled(true)
        TranscriptSidecar.files = files
        TextDeleteTestKit.reset(context)
        LibraryTextDeleter.enqueueWorker = { _, _ -> }
        files.put(folderUri, md, "old text with Chasing invoice 4021")
        context.getSharedPreferences("sidecar_marks", Context.MODE_PRIVATE).edit().clear().commit()
        com.baba.callvault.system.interop.SidecarMarks.markMayExist(context, md)
        files.creates = 0
    }

    @After
    fun tearDown() = runBlocking<Unit> {
        TextDeleteTestKit.reset(context)
        TranscriptSidecar.files = original
        AppPreferences(context).setWriteTranscriptSidecarEnabled(false)
        TranscriptDatabase.get(context).transcriptDao().deleteFor(CALL)
        TranscriptDatabase.get(context).summaryDao().deleteFor(CALL)
    }

    /** The delete's transaction, then one worker pass (what the queued worker runs). */
    private suspend fun deleteText(page: LibraryRowActions.Page) {
        LibraryTextDeleter.deleteNow(context, listOf(CALL), page, seq = 1L)
        com.baba.callvault.system.interop.TextSidecarRefresh.runOnce(context)
    }

    @Test
    fun `deleting the summary rewrites the sidecar without it`() = runBlocking<Unit> {
        deleteText(LibraryRowActions.Page.Summaries)

        val text = files.textOf(folderUri, md).orEmpty()
        assertTrue("the transcript stays", text.contains("hello there"))
        assertFalse("the deleted summary must be gone", text.contains("Chasing invoice 4021"))
    }

    @Test
    fun `deleting the transcript removes the sidecar when nothing remains`() = runBlocking<Unit> {
        TranscriptDatabase.get(context).summaryDao().deleteFor(CALL)

        deleteText(LibraryRowActions.Page.Transcripts)

        assertNull(files.textOf(folderUri, md))
        assertEquals(0, files.creates)
    }

    @Test
    fun `with sidecars off an existing file still loses the deleted summary, and none is created (R2-M4)`() = runBlocking<Unit> {
        AppPreferences(context).setWriteTranscriptSidecarEnabled(false)

        deleteText(LibraryRowActions.Page.Summaries)

        assertEquals(0, files.creates)
        assertFalse(files.textOf(folderUri, md)!!.contains("Chasing invoice 4021"))
    }

    @Test
    fun `the sidecar is rewritten off the calling thread`() = runBlocking<Unit> {
        val caller = Thread.currentThread()

        deleteText(LibraryRowActions.Page.Summaries)

        assertTrue("folder work must not run on the caller (main) thread", files.listThread != null && files.listThread !== caller)
    }

    @Test
    fun `resetting a transcript for a rerun removes the sidecar instead of writing a title-only stub`() = runBlocking<Unit> {
        TranscriptDatabase.get(context).summaryDao().deleteFor(CALL)

        TranscriptRepository.resetForRun(context, CALL)

        assertNull(files.textOf(folderUri, md))
        assertEquals(0, files.creates)
    }

    private companion object {
        const val CALL = "call.ogg"
    }
}
