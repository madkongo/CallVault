/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.userdata

/** Which catalog operation is changing which name owns user data. See [UserDataCarrier.carry]. */
enum class CarryPlan {
    /** Parts and merged inputs flow INTO a new merged recording. Copies only: the sources are retired afterwards. */
    MERGE,

    /** A merged recording's own marks flow back OUT to its parts. A move: carried rows leave the merged call. */
    UNMERGE,
}

/**
 * One name taking part in a carry, and where it sits on the merged timeline.
 *
 * @param offsetMs where this call starts inside the merged recording (0 for the merged recording itself).
 * @param durationMs how long it runs, or null when not known (then its transcript is not split by range).
 */
data class CarrySide(val name: String, val offsetMs: Long = 0L, val durationMs: Long? = null)
