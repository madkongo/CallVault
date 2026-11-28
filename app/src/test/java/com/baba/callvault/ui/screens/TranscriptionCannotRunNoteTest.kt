/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.R
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.SourceBlock
import com.baba.callvault.transcription.TranscriptionCanRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G10-F r2 (G-M1): when automatic transcription cannot progress, a Drive-only move no longer waits for it. The user must see that
 * where they already look, the transcription settings' mode note: the cause, and that calls moved to Drive only meanwhile are not
 * transcribed automatically.
 */
class TranscriptionCannotRunNoteTest {

    @Test
    fun `the warning names the cause when automatic transcription cannot run and calls move to Drive only`() {
        listOf(TranscriptionMode.AUTOMATIC, TranscriptionMode.AFTER_EACH_CALL).forEach { mode ->
            assertEquals(R.string.transcription_cannot_run_model_drive, transcriptionCannotRunNoteRes(TranscriptionCanRun.Blocker.MODEL_MISSING, StorageTarget.DRIVE, mode))
            assertEquals(R.string.transcription_cannot_run_cloud_drive, transcriptionCannotRunNoteRes(TranscriptionCanRun.Blocker.CLOUD_NOT_SET_UP, StorageTarget.DRIVE, mode))
            assertEquals(R.string.transcription_cannot_run_download_wifi_drive, transcriptionCannotRunNoteRes(TranscriptionCanRun.Blocker.MODEL_DOWNLOAD_WAITING_FOR_WIFI, StorageTarget.DRIVE, mode))
            assertEquals(R.string.transcription_cannot_run_download_retry_drive, transcriptionCannotRunNoteRes(TranscriptionCanRun.Blocker.MODEL_DOWNLOAD_RETRYING, StorageTarget.DRIVE, mode))
        }
    }

    @Test
    fun `no warning when it can run, when nothing moves to Drive only, or when nothing runs on its own`() {
        assertNull(transcriptionCannotRunNoteRes(null, StorageTarget.DRIVE, TranscriptionMode.AUTOMATIC))
        assertNull(transcriptionCannotRunNoteRes(TranscriptionCanRun.Blocker.MODEL_MISSING, StorageTarget.BOTH, TranscriptionMode.AUTOMATIC))
        assertNull(transcriptionCannotRunNoteRes(TranscriptionCanRun.Blocker.MODEL_MISSING, StorageTarget.LOCAL, TranscriptionMode.AUTOMATIC))
        assertNull(transcriptionCannotRunNoteRes(TranscriptionCanRun.Blocker.MODEL_MISSING, StorageTarget.DRIVE, TranscriptionMode.MANUAL))
    }

    @Test
    fun `the mode note reads the cause off the main thread and shows it`() {
        val note = SourceBlock.after("ui/screens/SettingsTranscriptionSection.kt", Regex("""fun TranscriptionModeNote\("""))
        assertTrue("the note does not show the live warning", note.contains("TranscriptionCannotRunNote.flow("))
        val live = SourceBlock.file("ui/screens/TranscriptionCannotRunNote.kt")
        assertTrue("the live note does not ask whether transcription can run", live.contains("TranscriptionCanRun.blocker("))
        assertTrue("the cause is not read on IO", live.contains("Dispatchers.IO"))
        assertTrue("the live note never applies the rule", live.contains("transcriptionCannotRunNoteRes("))
    }
}
