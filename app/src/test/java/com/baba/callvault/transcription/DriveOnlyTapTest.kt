/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import com.baba.callvault.R
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.ui.screens.failureCauseLabelOf
import org.junit.Test

/**
 * G10 §7.5 / §3 "Tap" (G10-F2): the confirmation of a Drive-only tap is pinned to the call's name, Drive URI and size. A change
 * while the dialog is open re-asks (with the new facts), a call that vanished stops, one now on the phone needs no download.
 */
class DriveOnlyTapTest {

    private val shown = DriveOnlyTap.Pinned("a.ogg", "content://drive/a", 5_000_000L)

    @Test
    fun `only a call with no device copy and a Drive copy is Drive-only`() {
        assertEquals(shown, DriveOnlyTap.pinnedOf("a.ogg", localUri = null, driveUri = "content://drive/a", driveSizeBytes = 5_000_000L))
        assertNull(DriveOnlyTap.pinnedOf("a.ogg", localUri = "content://dev/a", driveUri = "content://drive/a", driveSizeBytes = 5L))
        assertNull(DriveOnlyTap.pinnedOf("a.ogg", localUri = null, driveUri = null, driveSizeBytes = null))
    }

    @Test
    fun `an unconfirmed Drive size is 0, never a guess`() {
        assertEquals(0L, DriveOnlyTap.pinnedOf("a.ogg", null, "content://drive/a", driveSizeBytes = null)!!.sizeBytes)
    }

    @Test
    fun `the same facts go ahead`() {
        assertEquals(DriveOnlyTap.Decision.Proceed, DriveOnlyTap.decide(shown, current = shown.copy()))
    }

    @Test
    fun `a changed URI or size asks again with the new facts`() {
        val moved = shown.copy(driveUri = "content://drive/b")
        val grown = shown.copy(sizeBytes = 9L)
        assertEquals(DriveOnlyTap.Decision.Reask(moved), DriveOnlyTap.decide(shown, moved))
        assertEquals(DriveOnlyTap.Decision.Reask(grown), DriveOnlyTap.decide(shown, grown))
    }

    @Test
    fun `a call that is gone or not Drive-only any more is not downloaded`() {
        assertEquals(DriveOnlyTap.Decision.NotDriveOnly, DriveOnlyTap.decide(shown, current = null))
    }

    @Test
    fun `a failed download is worded on the row, an other failure is not`() {
        val failed = TranscriptEntry("a.ogg", TranscriptState.FAILED, errorMessage = RunnerSkipLines.FAILED_DRIVE_DOWNLOAD)
        assertEquals(R.string.transcript_failed_drive_download, failureCauseLabelOf(failed))
        assertNull(failureCauseLabelOf(failed.copy(state = TranscriptState.DONE)))
    }
}
