/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedResult

/**
 * The always-on words for the app's bounded calls to the host after a bring-up (G06-A, BabApps #436). Counts and fixed
 * words only: no names, numbers or exception messages.
 */
internal object StaleClearLine {

    /** Why a bounded host call gave no answer, or null when it answered ([BoundedResult.Done]). */
    fun unanswered(r: BoundedResult<*>): String? = when (r) {
        is BoundedResult.Done -> null
        BoundedResult.NoValue -> "no answer"
        BoundedResult.TimedOut -> "no answer within the bound"
        BoundedResult.Busy -> "an earlier call is still waiting"
        is BoundedResult.Threw -> "it threw ${r.error.javaClass.simpleName}"
    }

    /**
     * The line for the host's [StaleRecorderScan.DUMP_KEY] answer, or null when there is nothing to say (nothing to clear).
     * An empty answer is an older recorder that predates the key.
     */
    /** `<why>` or `<why>;cleared=<n>;failed=<n>;unreadable=<n>` (r3: a clear cut at its bound after some kills). */
    private fun describeUnknown(rest: String): String {
        val why = rest.substringBefore(';')
        val fields = rest.split(';').mapNotNull { f -> f.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].toIntOrNull() } }.toMap()
        val cleared = fields["cleared"] ?: 0
        val failed = fields["failed"] ?: 0
        val unreadable = fields["unreadable"] ?: 0
        val unread = if (unreadable > 0) "; $unreadable process entries could not be read" else ""
        return if (cleared + failed > 0) {
            "the recorder's clear stopped at its bound ($why) after clearing $cleared other recorder process(es), $failed could not be killed; the rest is unknown$unread"
        } else {
            "the recorder could not tell which processes to clear ($why); nothing was killed$unread"
        }
    }

    fun describe(answer: String): String? {
        if (answer.isEmpty()) return "the recorder gave no count of what it cleared (an older recorder)"
        if (answer.startsWith("unknown:")) return describeUnknown(answer.removePrefix("unknown:"))
        if (answer == "none") return "the recorder has not run its clear"
        val fields = answer.split(';').mapNotNull { f -> f.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].toIntOrNull() } }.toMap()
        val cleared = fields["cleared"]
        val failed = fields["failed"]
        // Absent in a recorder from round 1 of G06-A (two fields): read as 0, as that recorder never counted it.
        val unreadable = if ("unreadable" in fields) fields["unreadable"] else 0
        if (!answer.startsWith("v1;") || cleared == null || failed == null || unreadable == null) return "the recorder's count could not be read"
        val parts = listOfNotNull(
            "cleared $cleared other recorder process(es), $failed could not be killed".takeIf { cleared > 0 || failed > 0 },
            // A walk that could not read some entries must not look like a clean one (r2 M-1).
            "$unreadable process entries could not be read".takeIf { unreadable > 0 },
        )
        return parts.joinToString("; ").ifEmpty { null }
    }
}
