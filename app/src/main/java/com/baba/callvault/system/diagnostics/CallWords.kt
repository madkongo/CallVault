/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.LogTemplate

/**
 * The fixed words and small shapes the call path's always-on lines share (BabApps #484, R1): a template with no argument,
 * passed as an argument of a longer one, so a state reads the same bytes it did as a String and still holds nothing but ours.
 */
internal object CallWords {
    fun word(t: LogTemplate): Arg = Arg.line(SafeLine.of(t))

    /** A call-start or session serial (our own counter): printed as it is, within the Int range. */
    fun serial(n: Long): Arg = Arg.seq(n.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())

    /** A Boolean that may be unread: `null`, `true` or `false`, as the String template printed it. */
    fun triState(b: Boolean?): Arg = if (b == null) word(CallLines.WORD_NULL) else Arg.flag(b)

    /** Whole megabytes of a byte count, as `N MB`; a negative count (unread) is `unknown`. */
    fun megabytes(bytes: Long): Arg =
        if (bytes < 0L) word(CallLines.WORD_UNKNOWN) else Arg.line(SafeLine.of(CallLines.MB_VALUE, Arg.count((bytes / MB).toInt())))

    private const val MB = 1024L * 1024
}
