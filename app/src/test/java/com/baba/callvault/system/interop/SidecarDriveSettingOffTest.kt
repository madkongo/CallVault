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
 * R3-M3 (G11-A): with the sidecar setting off, the Drive `.md` is only ever replaced or deleted, never created; a Drive
 * listing that fails is FAILED (retried), never "absent". H3: a cleared text deletes the Drive copy too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SidecarDriveSettingOffTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val local: Uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ARec")
    private val drive: Uri = Uri.parse("content://com.google.android.apps.docs.storage/tree/abc")
    private val name = "call_20261127_111111.000+0200_out.ogg"
    private val md = TranscriptSidecar.sidecarNameFor(name)
    private val files = FakeSidecarFiles()
    private val original = TranscriptSidecar.files

    @Before
    fun setUp() = runBlocking {
        TranscriptSidecar.files = files
        AppPreferences(context).apply {
            setRecordingFolderUri(local)
            setDriveFolderUri(drive)
            setStorageTarget(StorageTarget.BOTH)
            setWriteTranscriptSidecarEnabled(false)
        }
        RecordingCatalog.recordLocal(context, name, Uri.parse("content://local/$name"), 10L, 1L, origin = RecordingOrigin.RECORDED)
        RecordingExtrasRepository.saveNote(context, name, "kept part")
        // A sidecar may exist (written while the setting was on): set after the note save, which settles nothing here.
        context.getSharedPreferences("sidecar_marks", Context.MODE_PRIVATE).edit().clear().commit()
        SidecarMarks.settle(context) // settled: a mark cleared later reads NONE, not UNKNOWN
        SidecarMarks.markMayExist(context, md)
        files.creates = 0
    }

    @After
    fun tearDown() = runBlocking {
        TranscriptSidecar.files = original
        AppPreferences(context).apply { setDriveFolderUri(null); setStorageTarget(StorageTarget.LOCAL) }
        RecordingExtrasRepository.saveNote(context, name, "")
        RecordingCatalog.removeName(context, name, CascadeReason.USER_DELETE)
    }

    private fun apply() = runBlocking { TranscriptSidecar.applyFor(context, name, settingOn = false) }

    @Test
    fun `local present, Drive absent - Drive side NOTHING, no Drive file created`() {
        files.put(local, md, "kept part and deleted part")
        assertEquals(SidecarApply.WROTE, apply())
        assertNull(files.textOf(drive, md))
        assertEquals(0, files.creates)
    }

    @Test
    fun `Drive present - overwritten so the deleted part leaves it`() {
        files.put(local, md, "kept part and deleted part")
        files.put(drive, md, "kept part and deleted part")
        assertEquals(SidecarApply.WROTE, apply())
        assertFalse(files.textOf(drive, md)!!.contains("deleted part"))
    }

    @Test
    fun `Drive listing fails - FAILED, retried, never read as absent`() {
        files.put(local, md, "kept part and deleted part")
        files.unlistable += drive
        assertEquals(SidecarApply.FAILED_KEPT, apply())
    }

    @Test
    fun `a cleared text deletes the Drive copy too, with no device file (a Drive-only target)`() = runBlocking {
        files.put(drive, md, "deleted words") // the Drive copy exists before the note is emptied
        RecordingExtrasRepository.saveNote(context, name, "")
        // No device file and the setting off: nothing on the device; the Drive file still loses the deleted text.
        assertEquals(SidecarApply.SKIPPED_BY_SETTING, apply())
        assertNull(files.textOf(drive, md))
    }
}
