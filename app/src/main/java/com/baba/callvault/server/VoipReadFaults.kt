/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * How long each side of an app-call capture was lost to failed reads (BabApps #432 §2d). A side whose read fails stops reading for
 * the rest of the call (its feeder ends; the file carries silence for it), so the lost stretch runs from the failure to the end of
 * the capture. One line in the capture diagnostics: `voip read faults: nearMs=<n> farMs=<n>`. Its own keys, so the carrier tally's
 * `longestRunMs=` reader never confuses the two. No line: no fault, or an older recorder (0).
 */
object VoipReadFaults {
    private const val PREFIX = "voip read faults:"
    private val PATTERN = Regex("""voip read faults: nearMs=(\d+) farMs=(\d+)""")

    /** The line, or null when neither side failed. [nearFailedAtMs]/[farFailedAtMs] are -1 when that side never failed. */
    fun line(nearFailedAtMs: Long, farFailedAtMs: Long, endMs: Long): String? {
        if (nearFailedAtMs < 0L && farFailedAtMs < 0L) return null
        fun lost(at: Long) = if (at < 0L) 0L else (endMs - at).coerceAtLeast(0L)
        return "$PREFIX nearMs=${lost(nearFailedAtMs)} farMs=${lost(farFailedAtMs)}"
    }

    /** The longer of the two sides' lost stretches in [text], 0 when none. */
    fun longestMsIn(text: String?): Long {
        val m = text?.let { PATTERN.find(it) } ?: return 0L
        return maxOf(m.groupValues[1].toLongOrNull() ?: 0L, m.groupValues[2].toLongOrNull() ?: 0L)
    }
}
