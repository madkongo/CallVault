/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.echo.OpeningLine
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.verdict.CaptureLevelTrack

/**
 * What the recorder said about one app call whose file was still being finished at the stop (BabApps #698, design D15): the
 * answer at the stop and the last one of the wait. The later one knows more, but once another call was accepted it speaks of
 * that call, and of this one it keeps no more than the finish line.
 */
internal class CallEndAnswer private constructor(
    /** The diagnostics the call is judged by. */
    val text: String?,
    /** The text to look for the `opening:` line in. */
    val opening: String?,
    /** Another call's answer took this one's place before its `opening:` line was read. */
    val isOpeningLost: Boolean,
) {
    companion object {
        fun of(first: String?, later: String?, id: Long): CallEndAnswer {
            val isOwn = FinishLine.parse(later)?.id == id
            val opening = listOf(later.takeIf { isOwn }, first).firstOrNull { OpeningLine.linesIn(it).isNotEmpty() }
            return CallEndAnswer(
                text = if (isOwn && saysMoreThanItsEnd(later)) withLevels(later.orEmpty(), first) else first ?: later,
                opening = opening,
                isOpeningLost = later != null && !isOwn && opening == null,
            )
        }

        private fun saysMoreThanItsEnd(text: String?): Boolean {
            val ends = OpeningLine.linesIn(text).toSet()
            return text.orEmpty().lineSequence().map { it.trim() }.any { it.isNotEmpty() && it !in ends && !FinishLine.isOne(it) }
        }

        /** [later], with the levels of [first] when it has none: the health lines of the last seconds are only in the later one. */
        private fun withLevels(later: String, first: String?): String {
            if (CaptureLevels.parse(later) != null || CaptureLevels.parse(first) == null) return later
            val levels = first.orEmpty().lines().filter { it.startsWith(CaptureLevels.PREFIX) || it.startsWith(CaptureLevelTrack.PREFIX) }
            return (levels + later).joinToString("\n")
        }
    }
}
