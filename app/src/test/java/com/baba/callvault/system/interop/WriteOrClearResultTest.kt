/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.system.interop.TranscriptSidecar.SidecarApply
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every row of §2.3's `applyFor` table (G11-A, N2-108), through the real rules and Room; only the provider is faked.
 * Before G11-A `writeOrClear` returned `false` for every row, and with the setting off it returned at once, so a `.md`
 * written while the setting was on kept the deleted text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WriteOrClearResultTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val folder: Uri = Uri.parse("content://tree/rec")
    private val name = "call_20261127_101010.000+0200_in.ogg"
    private val md = TranscriptSidecar.sidecarNameFor(name)
    private val files = FakeSidecarFiles()
    private val original = TranscriptSidecar.files

    @Before
    fun setUp() = runBlocking {
        TranscriptSidecar.files = files
        AppPreferences(context).setRecordingFolderUri(folder)
        AppPreferences(context).setStorageTarget(StorageTarget.LOCAL)
        RecordingCatalog.recordLocal(context, name, Uri.parse("content://local/$name"), 10L, 1L, origin = RecordingOrigin.RECORDED)
        // A sidecar may exist (written while the setting was on): the setting-off rows then do their I/O (r2 marks).
        context.getSharedPreferences("sidecar_marks", Context.MODE_PRIVATE).edit().clear().commit()
        SidecarMarks.settle(context) // settled: a mark cleared later reads NONE, not UNKNOWN
        SidecarMarks.markMayExist(context, md)
        Unit
    }

    @After
    fun tearDown() = runBlocking {
        TranscriptSidecar.files = original
        RecordingExtrasRepository.saveNote(context, name, "")
        RecordingCatalog.removeName(context, name, CascadeReason.USER_DELETE)
    }

    private suspend fun note(text: String) = RecordingExtrasRepository.saveNote(context, name, text)

    private fun apply(on: Boolean) = runBlocking { TranscriptSidecar.applyFor(context, name, settingOn = on) }

    @Test
    fun `on, no file, text - written`() = runBlocking {
        note("hello")
        assertEquals(SidecarApply.WROTE, apply(on = true))
        assertEquals(true, files.textOf(folder, md)?.contains("hello"))
    }

    @Test
    fun `on, file present, text - replaced in place, not duplicated`() = runBlocking {
        files.put(folder, md, "old words")
        note("new words")
        assertEquals(SidecarApply.WROTE, apply(on = true))
        assertEquals(0, files.creates)
        assertEquals(true, files.textOf(folder, md)?.contains("new words"))
    }

    @Test
    fun `on, file present, no text - deleted`() {
        files.put(folder, md, "deleted words")
        assertEquals(SidecarApply.CLEARED, apply(on = true))
        assertNull(files.textOf(folder, md))
    }

    @Test
    fun `off, file present, no text - deleted`() {
        files.put(folder, md, "deleted words")
        assertEquals(SidecarApply.CLEARED, apply(on = false))
        assertNull(files.textOf(folder, md))
    }

    @Test
    fun `off, file present, text - the existing file is replaced so a deleted part leaves it`() = runBlocking {
        files.put(folder, md, "kept part and deleted part")
        note("kept part")
        assertEquals(SidecarApply.WROTE, apply(on = false))
        assertEquals(0, files.creates)
        assertFalse(files.textOf(folder, md)!!.contains("deleted part"))
    }

    @Test
    fun `off, no file, text - nothing is created`() = runBlocking {
        note("hello")
        assertEquals(SidecarApply.SKIPPED_BY_SETTING, apply(on = false))
        assertEquals(0, files.creates)
    }

    @Test
    fun `off, no file, no text - nothing`() {
        assertEquals(SidecarApply.SKIPPED_BY_SETTING, apply(on = false))
        assertEquals(0, files.creates)
    }

    @Test
    fun `on, no file, no text - nothing holds text, from a positive listing`() {
        assertEquals(SidecarApply.CLEARED, apply(on = true))
        assertEquals(0, files.creates)
    }

    @Test
    fun `a listing that fails is FAILED, never no file, with the setting on or off`() {
        files.put(folder, md, "deleted words")
        files.unlistable += folder
        assertEquals(SidecarApply.FAILED_KEPT, apply(on = true))
        assertEquals(SidecarApply.FAILED_KEPT, apply(on = false))
        assertEquals("deleted words", files.textOf(folder, md))
    }

    @Test
    fun `a refused delete is FAILED, not CLEARED`() {
        files.put(folder, md, "deleted words")
        files.refuseDelete = true
        assertEquals(SidecarApply.FAILED_KEPT, apply(on = true))
    }

    @Test
    fun `L4 - no new file beside a recording that reads gone (no catalog row, no transcript row)`() = runBlocking {
        note("a note queued just before the delete")
        RecordingCatalog.forgetName(context, name)
        assertEquals(SidecarApply.SKIPPED_BY_SETTING, apply(on = true))
        assertEquals(0, files.creates)
    }

    @Test
    fun `the backfill waits for a retry when the folder cannot be listed`() = runBlocking {
        AppPreferences(context).setWriteTranscriptSidecarEnabled(true)
        files.unlistable += folder
        try {
            assertFalse(TranscriptSidecar.backfillAll(context))
        } finally {
            AppPreferences(context).setWriteTranscriptSidecarEnabled(false)
        }
    }
}
