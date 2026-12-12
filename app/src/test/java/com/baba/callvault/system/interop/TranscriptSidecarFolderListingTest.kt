/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The sidecar backfill lists the recording folder once, however many recordings it writes for
 * (BabApps item 6). [DocumentFile.findFile] lists the whole folder on each call, about 18 s each on a
 * phone with 3,000 files.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptSidecarFolderListingTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val folderUri: android.net.Uri = "content://tree/folder".toUri()
    private val names = (1..5).map { "call_$it.ogg" }

    private val files = FakeSidecarFiles()
    private val original = TranscriptSidecar.files

    @Before
    fun setUp() = runBlocking {
        TranscriptSidecar.files = files
        names.forEach {
            RecordingCatalog.recordLocal(context, it, "content://local/$it".toUri(), 10L, 1L, origin = RecordingOrigin.RECORDED)
            RecordingExtrasRepository.saveNote(context, it, "note for $it")
        }
        AppPreferences(context).setRecordingFolderUri(folderUri)
        AppPreferences(context).setWriteTranscriptSidecarEnabled(true)
    }

    @After
    fun tearDown() = runBlocking {
        AppPreferences(context).setWriteTranscriptSidecarEnabled(false)
        names.forEach { RecordingCatalog.removeName(context, it, CascadeReason.USER_DELETE) }
        TranscriptSidecar.files = original
    }

    @Test
    fun `backfill lists the folder once and replaces an existing file in place`() = runBlocking {
        files.put(folderUri, "call_1.md", "stale")
        files.listings = 0
        files.creates = 0

        assertTrue(TranscriptSidecar.backfillAll(context))

        assertEquals(1, files.listings)
        // The stale call_1.md was overwritten in place; the others were created: one file per recording, no duplicates.
        assertEquals(names.size - 1, files.creates)
        assertTrue(files.textOf(folderUri, "call_1.md")!!.contains("note for call_1.ogg"))
    }

    @Test
    fun `the index finds, replaces and forgets files by name`() {
        val a = "content://tree/folder/a.md".toUri()
        val index = TranscriptSidecar.FolderIndex(folderUri, mapOf("a.md" to a))
        assertTrue(index.contains("a.md"))
        assertEquals(a, index.remove("a.md"))
        assertEquals(null, index.remove("a.md"))
    }
}
