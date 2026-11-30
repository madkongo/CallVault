/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.LogKeyed

/**
 * What one route's folded not-recorded notice remembers (W3-G12 §4.1): the run of one problem across calls.
 * [cause] is the run's own cause (its worst), [lastLoudAt] is per cause the last time it alerted on this route.
 */
data class RouteRun(
    val cause: NoticeCause,
    val runSince: Long,
    /** Calls the run has held, this one included. */
    val count: Int,
    val silentSinceLoud: Int,
    /** The user swiped the run's last post away: the next failure alerts again. */
    val swiped: Boolean,
    val callKey: Long,
    val causesThisCall: List<NoticeCause>,
    val lastLoudAt: Map<NoticeCause, Long>,
) {
    /** The cause shown for this call: the most severe, the first one on a tie. */
    val shown: NoticeCause get() = causesThisCall.maxByOrNull { it.severity.ordinal } ?: cause

    /** The causes of this call besides [shown], in the order they came. */
    val also: List<NoticeCause> get() = causesThisCall.filter { it != shown }
}

/** Why a post was loud or silent: the always-on line carries it as a constant (never text). */
enum class FoldWhy(override val logKey: String) : LogKeyed {
    FIRST("first"),
    STATE_LOST("state-lost"),
    SAME_CALL("same-call"),
    SWIPED("swiped"),
    SEVERITY_RISE("severity-rise"),
    OTHER_CAUSE_RECENT("other-cause-recent"),
    OTHER_CAUSE_NEW("other-cause-new"),
    SAME_CAUSE_QUIET("same-cause-quiet"),
    SAME_CAUSE_FIFTH("same-cause-fifth"),
    SAME_CAUSE_DAY("same-cause-day"),

    /** Not from the table: the call had already alerted on the error channel (another notice, free space or folder), so this one is silent. */
    CALL_ALERTED("call-alerted"),

    /** Not from the table: the buzz was skipped because the phone would not alert on that channel or filter (a silenced channel, Do Not Disturb). */
    CHANNEL_SILENCED("channel-silenced"),
    DO_NOT_DISTURB("dnd"),
}

/** The verdict for one post: [loud] asks for an alert (the call's alert budget may still silence it), [next] is the state to keep. */
data class FoldDecision(val loud: Boolean, val why: FoldWhy, val next: RouteRun, val repeatOfCall: Boolean)

/**
 * The decision table of W3-G12 §4.1 for posting a PHONE or APP notice, as a pure function of the saved run, the new cause and the call.
 * The first notice always alerts (R29's promise); only repeats fold.
 */
object NoticeFold {

    const val DAY_MS = 24L * 60 * 60 * 1000

    /** After this many silent repeats the next one alerts again. */
    const val SILENT_LIMIT = 5

    /**
     * [callKey] is null for a path with no session: it counts as a new call every time. [prev] null is a first notice or a lost state.
     */
    fun decide(prev: RouteRun?, stateLost: Boolean, cause: NoticeCause, callKey: Long?, now: Long, budgetOpen: Boolean = true): FoldDecision {
        val table = table(prev, stateLost, cause, callKey, now)
        return if (table.loud && !budgetOpen) silenced(prev, table) else table
    }

    /**
     * A post the table calls loud that the call's alert budget silences is stored as the silent post it is: the cause's last alert time
     * and the run's counters stay what they were, so the user was not told and the next call's same cause alerts (Q1: told only when told).
     */
    private fun silenced(prev: RouteRun?, loud: FoldDecision): FoldDecision {
        val next = loud.next.copy(
            lastLoudAt = prev?.lastLoudAt ?: emptyMap(),
            silentSinceLoud = if (prev != null) prev.silentSinceLoud + 1 else 0,
            swiped = prev?.swiped ?: false,
        )
        return FoldDecision(false, FoldWhy.CALL_ALERTED, next, loud.repeatOfCall)
    }

    private fun table(prev: RouteRun?, stateLost: Boolean, cause: NoticeCause, callKey: Long?, now: Long): FoldDecision {
        val key = callKey ?: -now
        if (prev == null) return loudNewRun(cause, key, now, if (stateLost) FoldWhy.STATE_LOST else FoldWhy.FIRST, emptyMap())

        // Same call as the last post: one alert per call, so this updates silently (the most severe cause wins the text).
        if (callKey != null && prev.callKey == callKey) {
            val causes = if (cause in prev.causesThisCall) prev.causesThisCall else prev.causesThisCall + cause
            val raised = if (cause.severity > prev.cause.severity) cause else prev.cause
            return FoldDecision(false, FoldWhy.SAME_CALL, prev.copy(cause = raised, causesThisCall = causes), repeatOfCall = true)
        }

        val newCall = prev.copy(callKey = key, causesThisCall = listOf(cause), count = prev.count + 1)
        val lastLoudOfCause = prev.lastLoudAt[cause]
        val recent = lastLoudOfCause != null && now - lastLoudOfCause in 0 until DAY_MS

        return when {
            prev.swiped -> FoldDecision(
                true, FoldWhy.SWIPED,
                newCall.copy(cause = worst(prev.cause, cause), swiped = false, silentSinceLoud = 0, lastLoudAt = prev.lastLoudAt + (cause to now)), false,
            )
            cause.severity > prev.cause.severity -> loudNewRun(cause, key, now, FoldWhy.SEVERITY_RISE, prev.lastLoudAt)
            cause != prev.cause && recent -> FoldDecision(false, FoldWhy.OTHER_CAUSE_RECENT, newCall, false)
            cause != prev.cause -> loudNewRun(cause, key, now, FoldWhy.OTHER_CAUSE_NEW, prev.lastLoudAt)
            !recent -> FoldDecision(true, FoldWhy.SAME_CAUSE_DAY, newCall.copy(silentSinceLoud = 0, lastLoudAt = prev.lastLoudAt + (cause to now)), false)
            prev.silentSinceLoud >= SILENT_LIMIT ->
                FoldDecision(true, FoldWhy.SAME_CAUSE_FIFTH, newCall.copy(silentSinceLoud = 0, lastLoudAt = prev.lastLoudAt + (cause to now)), false)
            else -> FoldDecision(false, FoldWhy.SAME_CAUSE_QUIET, newCall.copy(silentSinceLoud = prev.silentSinceLoud + 1), false)
        }
    }

    private fun worst(a: NoticeCause, b: NoticeCause): NoticeCause = if (b.severity > a.severity) b else a

    private fun loudNewRun(cause: NoticeCause, key: Long, now: Long, why: FoldWhy, lastLoudAt: Map<NoticeCause, Long>) = FoldDecision(
        true, why,
        RouteRun(cause, runSince = now, count = 1, silentSinceLoud = 0, swiped = false, callKey = key, causesThisCall = listOf(cause), lastLoudAt = lastLoudAt + (cause to now)),
        repeatOfCall = false,
    )

    // ---- the stored form: one line, closed words and numbers only --------------------------------------------------------------------

    private const val VERSION = "v1"

    fun encode(run: RouteRun): String = listOf(
        VERSION, run.cause.name, run.runSince, run.count, run.silentSinceLoud, if (run.swiped) 1 else 0, run.callKey,
        run.causesThisCall.joinToString(",") { it.name },
        run.lastLoudAt.entries.joinToString(",") { "${it.key.name}=${it.value}" },
    ).joinToString("|")

    /** The run saved in [text], or null when it is absent, from another version or damaged in any part (a lost state, never a guess). */
    fun decode(text: String?): RouteRun? {
        if (text.isNullOrEmpty()) return null
        return runCatching {
            val p = text.split("|", limit = 9)
            if (p.size != 9 || p[0] != VERSION) return null
            RouteRun(
                cause = NoticeCause.valueOf(p[1]),
                runSince = p[2].toLong(),
                count = p[3].toInt(),
                silentSinceLoud = p[4].toInt(),
                swiped = when (p[5]) { "1" -> true; "0" -> false; else -> return null },
                callKey = p[6].toLong(),
                causesThisCall = p[7].split(",").filter { it.isNotEmpty() }.map { NoticeCause.valueOf(it) },
                lastLoudAt = p[8].split(",").filter { it.isNotEmpty() }.associate { entry ->
                    val kv = entry.split("=")
                    if (kv.size != 2) return null
                    NoticeCause.valueOf(kv[0]) to kv[1].toLong()
                },
            )
        }.getOrNull()
    }
}
