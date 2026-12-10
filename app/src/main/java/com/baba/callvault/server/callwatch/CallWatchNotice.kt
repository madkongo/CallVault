/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

/**
 * The notice table (design §5.8, r4 M5): the cell level first, then the per-call level. Pure; the app feeds it the parsed dump for the
 * dead window, the call-log count of carrier calls in that window (null = call history unreadable) and whether VoIP recording is on.
 */
object CallWatchNotice {
    enum class State { COVERED, PARTIAL, NOT_COVERED }

    data class Verdict(val state: State, val reasons: List<String>, val recorded: Int, val notRecorded: Int, val callsInWindow: Int?)

    fun decide(read: CallWatchDump.Read?, windowStart: Long, windowEnd: Long, callLogCalls: Int?, voipOn: Boolean): Verdict {
        if (read == null) return Verdict(State.NOT_COVERED, listOf("unreadable"), 0, 0, callLogCalls)
        val calls = read.calls.filter { it.wall in windowStart..windowEnd }
        val recorded = calls.count { it.outcome == CallWatch.Outcome.RECORDED }
        val notRecorded = calls.count { it.outcome !in setOf(CallWatch.Outcome.RECORDED, CallWatch.Outcome.SKIPPED, CallWatch.Outcome.APP) }
        fun v(state: State, reasons: List<String>) = Verdict(state, reasons, recorded, notRecorded, callLogCalls)
        // Cell level: the watch unusable for the window, or a cell that only counts.
        if (!read.isLive) return v(State.NOT_COVERED, listOf("watch_${read.watch.lowercase()}"))
        if (read.api < com.baba.callvault.services.recording.callwatch.CallWatchSwitch.MIN_RECORDER_LEVEL) return v(State.NOT_COVERED, listOf("recorder_old"))
        when (read.cell) {
            WatchCell.NOT_COVERED -> return v(State.NOT_COVERED, listOf("cell_${read.cellReason}"))
            WatchCell.COUNT_ONLY -> return v(State.NOT_COVERED, listOf("count_only_${read.cellReason}"))
            WatchCell.RECORD -> Unit
        }
        // Per-call level: hard reasons first (they make it NOT_COVERED), then the per-call COUNT_ONLY ones (PARTIAL).
        val hard = mutableListOf<String>()
        if (callLogCalls == null) hard += "call_log_unreadable"
        calls.filter { it.outcome == CallWatch.Outcome.MISSED }.forEach { hard += it.verdict }
        calls.filter { it.outcome == CallWatch.Outcome.COUNT_CELL || it.outcome == CallWatch.Outcome.NOT_COVERED }.forEach { hard += it.verdict }
        // A call-log row matched by nothing the watch logged is missed whatever the watch said.
        if (callLogCalls != null && callLogCalls > calls.size) hard += "unmatched_call_log_rows"
        if (hard.isNotEmpty()) return v(State.NOT_COVERED, hard.distinct())
        val partial = mutableListOf<String>()
        calls.filter { it.outcome == CallWatch.Outcome.COUNT_CALL }.forEach { partial += it.verdict }
        if (read.regs.split(',').any { it.endsWith(":lost") || it.endsWith(":failed") }) partial += "sub_not_watched"
        if (voipOn) partial += "voip_not_recorded"
        return if (partial.isNotEmpty()) v(State.PARTIAL, partial.distinct()) else v(State.COVERED, emptyList())
    }
}
