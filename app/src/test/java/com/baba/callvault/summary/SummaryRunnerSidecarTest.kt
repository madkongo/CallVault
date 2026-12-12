/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import com.baba.callvault.system.interop.FakeSidecarFiles
import com.baba.callvault.system.interop.TranscriptSidecar
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * C112: with "save transcript and notes beside the recording" on, storing a summary must rewrite the
 * `.md` file, which until then carried a transcript but no summary.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SummaryRunnerSidecarTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val folderUri: Uri = "content://tree/folder".toUri()

    @Before
    fun setUp() = runBlocking {
        val dao = TranscriptDatabase.get(context).transcriptDao()
        dao.upsertTranscript(TranscriptEntry(CALL, TranscriptState.DONE, "m", "en", 0L, null))
        dao.replaceSegments(CALL, listOf(TranscriptSegmentEntry(displayName = CALL, startMs = 0L, endMs = 1000L, text = "hello there", speaker = null)))
        AppPreferences(context).setRecordingFolderUri(folderUri)
        AppPreferences(context).setWriteTranscriptSidecarEnabled(true)
        TranscriptSidecar.files = files
    }

    private val files = FakeSidecarFiles()
    private val original = TranscriptSidecar.files

    @After
    fun tearDown() = runBlocking {
        TranscriptSidecar.files = original
        AppPreferences(context).setWriteTranscriptSidecarEnabled(false)
        TranscriptDatabase.get(context).transcriptDao().deleteFor(CALL)
        TranscriptDatabase.get(context).summaryDao().deleteFor(CALL)
    }

    @Test
    fun `storing a summary rewrites the transcript sidecar so it carries the summary`() = runBlocking {
        val host = object : SummaryModelHost {
            override suspend fun run(modelPath: String, block: suspend (SummarySession) -> CallSummary?): CallSummary? =
                block { _, _, _ ->
                    """{"intent":"Chasing invoice 4021","summary":"Something was said.","keyPoints":[],"decisions":[],"actionItems":[],"keyFacts":[]}"""
                }
        }

        SummaryRunner(context, host, wasAborted = { false }).run(CALL, "m", "/p", "en", now = 1L)

        assertEquals(1, files.creates)
        assertTrue("the sidecar must carry the summary", files.textOf(folderUri, "call.md").orEmpty().contains("Chasing invoice 4021"))
    }

    private companion object {
        const val CALL = "call.ogg"
    }
}
