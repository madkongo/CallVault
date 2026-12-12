/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SwitchLines

/**
 * The always-on words for the app's bounded calls to the host after a bring-up (G06-A, BabApps #436). Counts and fixed
 * words only: no names, numbers or exception messages.
 */
internal object StaleClearLine {

    /** Why a bounded host call gave no answer, or null when it answered ([BoundedResult.Done]). */
    fun unansweredLine(r: BoundedResult<*>): SafeLine? = when (r) {
        is BoundedResult.Done -> null
        BoundedResult.NoValue -> SafeLine.of(SwitchLines.SW_UA_NO_ANSWER)
        BoundedResult.TimedOut -> SafeLine.of(SwitchLines.SW_UA_TIMED_OUT)
        BoundedResult.Busy -> SafeLine.of(SwitchLines.SW_UA_BUSY)
        is BoundedResult.Threw -> SafeLine.of(SwitchLines.SW_UA_THREW, Arg.cls(r.error))
    }

    fun unanswered(r: BoundedResult<*>): String? = unansweredLine(r)?.render()

    private fun count(n: Int): Arg = Arg.count(n)

    private fun unreadableTail(unreadable: Int): Arg =
        if (unreadable > 0) Arg.line(SafeLine.of(SwitchLines.SW_CL_UNREADABLE_TAIL, count(unreadable))) else SwitchWords.word(SwitchLines.SW_EMPTY)

    /** The scan's own short reason (`timeout`, `busy`, `threw`, `none`), as a closed word. */
    private fun whyWord(why: String): Arg = SwitchWords.word(
        when (why) {
            "timeout" -> SwitchLines.SW_CL_WHY_TIMEOUT
            "busy" -> SwitchLines.SW_CL_WHY_BUSY
            "threw" -> SwitchLines.SW_CL_WHY_THREW
            "none" -> SwitchLines.SW_CL_WHY_NONE
            else -> SwitchLines.SW_CL_WHY_OTHER
        },
    )

    /** `<why>` or `<why>;cleared=<n>;failed=<n>;unreadable=<n>` (r3: a clear cut at its bound after some kills). */
    private fun describeUnknown(rest: String): SafeLine {
        val why = rest.substringBefore(';')
        val fields = rest.split(';').mapNotNull { f -> f.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].toIntOrNull() } }.toMap()
        val cleared = fields["cleared"] ?: 0
        val failed = fields["failed"] ?: 0
        val unreadable = fields["unreadable"] ?: 0
        return if (cleared + failed > 0) {
            SafeLine.of(SwitchLines.SW_CL_STOPPED_AT_BOUND, whyWord(why), count(cleared), count(failed), unreadableTail(unreadable))
        } else {
            SafeLine.of(SwitchLines.SW_CL_COULD_NOT_TELL, whyWord(why), unreadableTail(unreadable))
        }
    }

    /**
     * The line for the host's [StaleRecorderScan.DUMP_KEY] answer, or null when there is nothing to say (nothing to clear).
     * An empty answer is an older recorder that predates the key.
     */
    fun describeLine(answer: String): SafeLine? {
        if (answer.isEmpty()) return SafeLine.of(SwitchLines.SW_CL_OLDER_RECORDER)
        if (answer.startsWith("unknown:")) return describeUnknown(answer.removePrefix("unknown:"))
        if (answer == "none") return SafeLine.of(SwitchLines.SW_CL_NOT_RUN)
        val fields = answer.split(';').mapNotNull { f -> f.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].toIntOrNull() } }.toMap()
        val cleared = fields["cleared"]
        val failed = fields["failed"]
        // Absent in a recorder from round 1 of G06-A (two fields): read as 0, as that recorder never counted it.
        val unreadable = if ("unreadable" in fields) fields["unreadable"] else 0
        if (!answer.startsWith("v1;") || cleared == null || failed == null || unreadable == null) return SafeLine.of(SwitchLines.SW_CL_COUNT_UNREADABLE)
        val parts = listOfNotNull(
            SafeLine.of(SwitchLines.SW_CL_CLEARED, count(cleared), count(failed)).takeIf { cleared > 0 || failed > 0 },
            // A walk that could not read some entries must not look like a clean one (r2 M-1).
            SafeLine.of(SwitchLines.SW_CL_ENTRIES_UNREADABLE, count(unreadable)).takeIf { unreadable > 0 },
        )
        return when (parts.size) {
            0 -> null
            1 -> parts[0]
            else -> SafeLine.of(SwitchLines.SW_CL_JOIN, Arg.line(parts[0]), Arg.line(parts[1]))
        }
    }

    fun describe(answer: String): String? = describeLine(answer)?.render()
}
