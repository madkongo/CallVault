/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

/**
 * Which two app-call recordings are one conversation cut by a phone call (audit #7, review C1 interim).
 *
 * Answering a phone call during an app call ends the app recording so the phone call can be recorded; going back to the
 * app call then starts a new file. The two parts are told apart from any two calls with the same person by what lies
 * between them: the SAME app and contact, one carrier call that starts when the first part ended, and the second part
 * starting soon after that carrier call ended. Anything less exact is left alone. The result is only ever a suggestion: nothing is merged without the user's tap.
 *
 * Pure, so the rules are tested; [AppCallJoinSuggestion] gathers the facts and offers the join; the user's tap runs the merge.
 */
object AppCallResumeMatcher {

    /** A recording as the matcher needs it. [endMs] is null when its length is unknown. */
    data class Call(
        val name: String,
        val startMs: Long,
        val endMs: Long?,
        val app: String?,
        val contact: String?,
        val isCarrier: Boolean,
    )

    /** [first] is joined with [then] after it, in that order. */
    data class Pair(val first: String, val then: String)

    /** How far the phone call's start may be from the end of the first app part (the answer ends it, give or take clocks). */
    const val CARRIER_START_TOLERANCE_MS = 20_000L

    /** How long after the phone call ended the app call may take to be recorded again. */
    const val RESUME_WINDOW_MS = 60_000L

    /** Only a resumption this recent is merged; older history is never merged behind the user's back. */
    const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    fun pairs(calls: List<Call>, nowMs: Long, skip: Set<String> = emptySet()): List<Pair> {
        val appCalls = calls
            .filter { !it.isCarrier && it.endMs != null && !it.app.isNullOrBlank() && !it.contact.isNullOrBlank() && it.name !in skip }
            .sortedBy { it.startMs }
        val carriers = calls.filter { it.isCarrier && it.endMs != null }

        val found = mutableListOf<Pair>()
        for (first in appCalls) {
            val then = nextPartOf(first, appCalls) ?: continue
            if (nowMs - then.startMs > MAX_AGE_MS) continue
            if (!phoneCallBetween(first, then, carriers)) continue
            if (otherCallWithContactBetween(first, then, calls)) continue
            found += Pair(first.name, then.name)
        }
        // A part is joined to one neighbour only: where two pairs share a recording, the earlier pair stands.
        val used = HashSet<String>()
        return found.filter { used.add(it.first) && used.add(it.then) }
    }

    /** The next recording of the same app and contact after [first], whatever lies between. */
    private fun nextPartOf(first: Call, appCalls: List<Call>): Call? = appCalls.firstOrNull {
        it.startMs > first.endMs!! && sameConversation(first, it)
    }

    /** Any other app call with the same contact, in any app, between the two parts: then it is not one clean interruption. */
    private fun otherCallWithContactBetween(first: Call, then: Call, calls: List<Call>): Boolean = calls.any {
        !it.isCarrier && it.name != first.name && it.name != then.name &&
            it.contact?.trim().equals(first.contact!!.trim(), ignoreCase = true) &&
            it.startMs >= first.endMs!! && it.startMs <= then.startMs
    }

    private fun sameConversation(a: Call, b: Call): Boolean =
        a.app.equals(b.app, ignoreCase = true) && a.contact!!.trim().equals(b.contact!!.trim(), ignoreCase = true)

    /** Exactly one carrier call lies in the gap, starting with the first part's end and ending just before the second starts. */
    private fun phoneCallBetween(first: Call, then: Call, carriers: List<Call>): Boolean {
        val inGap = carriers.filter {
            it.startMs >= first.endMs!! - CARRIER_START_TOLERANCE_MS && it.startMs <= then.startMs + CARRIER_START_TOLERANCE_MS
        }
        val phone = inGap.singleOrNull() ?: return false
        val startsWithTheEnd = kotlin.math.abs(phone.startMs - first.endMs!!) <= CARRIER_START_TOLERANCE_MS
        val resumedSoon = then.startMs - phone.endMs!! in -CARRIER_START_TOLERANCE_MS..RESUME_WINDOW_MS
        return startsWithTheEnd && resumedSoon
    }
}
