/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine

/** The trash's always-on lines (#539 part A): counts, codes and classes only, never a name, a number or a URI. Never throws. */
internal class TrashLog(private val context: Context) {
    /** Takes a built [SafeLine] so the log guards can see the [Arg] kind behind every position at the call site. */
    fun line(line: SafeLine) {
        runCatching { CallEndLog.record(context, line) }
    }
}

/** Why the low-space empty did nothing, for [TrashFileLines.LOW_SPACE_SKIPPED] (printed as a code). */
internal enum class TrashSkip { FROZEN, OTHER_VOLUME, FREE_UNREADABLE, NOTHING_ON_VOLUME }

/** Codes for the trash's always-on lines: which step, and how a restore ended. */
internal enum class TrashOp {
    RESTORE, USER_TAP, TIMED, LOW_SPACE, DRAIN,
    RESTORED, RESTORED_DRIVE_GONE, NAME_TAKEN, NEWER_TEXT, FOLDER_UNREACHABLE, UNKNOWN, NOT_IN_TRASH, FILES_GONE,
}
