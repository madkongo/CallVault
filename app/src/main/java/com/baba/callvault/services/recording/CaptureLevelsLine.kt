/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * The capture levels as typed parts of an always-on line (BabApps #484, R1): `ch=2 ms=61000 p0=1 p1=2 tail0=5 gap0=7`, the
 * text [CaptureLevels.line] gives without its prefix, built from the same numbers. The recorder's own line is a machine line
 * the app parses and is not touched; this only mirrors it for the call path's lines (CallPathSafeLogGoldenTest holds the two equal).
 */
internal object CaptureLevelsLine {
    fun of(l: CaptureLevels): SafeLine = SafeLine.of(
        CallLines.LEVELS,
        Arg.count(l.channels), Arg.ms(l.millis), Arg.count(l.peak0), Arg.count(l.peak1),
        optional(CallLines.LEVELS_TAIL, l.trailingZeroMs), optional(CallLines.LEVELS_GAP, l.recoveredZeroMs),
    )

    private fun optional(t: CallLines, value: Long): Arg =
        if (value >= 0) Arg.line(SafeLine.of(t, Arg.ms(value))) else CallWords.word(CallLines.WORD_EMPTY)
}
