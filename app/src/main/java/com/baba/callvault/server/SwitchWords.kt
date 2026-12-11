/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines
import com.baba.callvault.utils.safelog.templates.SwitchLines

/** The closed words of the mode-switch and bring-up lines (BabApps #484 A2): a cause code is looked up, never copied into a line. */
internal object SwitchWords {

    fun word(t: SwitchLines): Arg = Arg.line(SafeLine.of(t))

    /** A [SwitchCause] code as the old text: one of the switch's own codes, `NOT_READY_<status>`, or a readiness notice name. */
    fun cause(code: String): Arg {
        SwitchLines.entries.firstOrNull { it.name.startsWith("SW_CAUSE_") && it.text == code }?.let { return word(it) }
        if (code.startsWith(NOT_READY_PREFIX)) {
            ShizukuStatus.entries.firstOrNull { it.name == code.removePrefix(NOT_READY_PREFIX) }
                ?.let { return Arg.line(SafeLine.of(SwitchLines.SW_CAUSE_NOT_READY, Arg.code(it))) }
        }
        ReadinessNotice.entries.firstOrNull { it.name == code }?.let { return Arg.code(it) }
        return Arg.line(SafeLine.of(MiscLines.WORD_OTHER))
    }

    fun causeOrNone(cause: SwitchCause?): Arg = if (cause == null) word(SwitchLines.SW_NONE_DASH) else cause(cause.code)

    private const val NOT_READY_PREFIX = "NOT_READY_"
}
