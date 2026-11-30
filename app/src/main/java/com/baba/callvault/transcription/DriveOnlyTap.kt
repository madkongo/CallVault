/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

/**
 * The facts a Drive-only Transcribe tap confirms (G10 §7.5, #216): "This call is only in Drive. Transcribing downloads it
 * (X MB) for this run and removes the download afterwards."
 *
 * The dialog is pinned to the call's name, Drive URI and size. The library can change while it is open (a sync finished, a
 * rename, the file replaced), so the confirm button re-reads the call and asks [decide]: the same facts go ahead, different
 * facts ask again with the new ones, and a call that is no longer Drive-only (gone, or now on the phone) starts nothing here.
 */
object DriveOnlyTap {

    /** What the user was shown. [sizeBytes] is 0 when Drive's size is not confirmed (the dialog then names no size). */
    data class Pinned(val name: String, val driveUri: String, val sizeBytes: Long)

    sealed interface Decision {
        data object Proceed : Decision
        data class Reask(val now: Pinned) : Decision
        data object NotDriveOnly : Decision
    }

    /** The pinned facts of a call with no device copy and a Drive copy; null for any other call. */
    fun pinnedOf(name: String, localUri: String?, driveUri: String?, driveSizeBytes: Long?): Pinned? =
        if (localUri == null && driveUri != null) Pinned(name, driveUri, driveSizeBytes ?: 0L) else null

    fun decide(shown: Pinned, current: Pinned?): Decision = when {
        current == null || current.name != shown.name -> Decision.NotDriveOnly
        current == shown -> Decision.Proceed
        else -> Decision.Reask(current)
    }
}
