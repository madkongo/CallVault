/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.data.health.ClockReading
import com.baba.callvault.data.health.ClockSteps
import com.baba.callvault.data.health.ExpectBoundary
import com.baba.callvault.data.health.ExpectState
import com.baba.callvault.data.health.ExpectationHistory
import com.baba.callvault.data.health.UncheckedCalls
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines

/**
 * The report's two always-on sections of the gap sweep's evidence (G12-A2, design W3-G12 §3.2): the recording settings history (one
 * line per boundary, so a reader sees what the sweep judged by) and the clock evidence (what could have put a call on the wrong side
 * of a change). Typed lines only, with no number but a count, a stamp under a key the redactor keeps, or a size in ms. It outlives the
 * decisions file.
 */
object ReportSettingsHistory {

    const val HISTORY_HEADING = "--- Recording settings history (always on) ---"
    const val CLOCK_HEADING = "--- Clock evidence (always on) ---"

    /** Both sections, each ending with a closing rule. A history that cannot be read says so (never an empty section). */
    fun lines(context: Context): List<String> {
        val app = context.applicationContext
        val loaded = runCatching { ExpectationHistory.of(app).load() }.getOrNull()
        val logSteps = runCatching { UncheckedCalls.of(app).steps() }.getOrDefault(emptyList())
        return history(loaded) + clock(loaded?.readings, logSteps)
    }

    internal fun history(loaded: ExpectationHistory.Loaded?): List<String> = buildList {
        add(HISTORY_HEADING)
        if (loaded == null) { add(UNREADABLE); add(RULE); return@buildList }
        loaded.sinceMs?.let { add(SafeLine.of(DecisionLines.HISTORY_SINCE, changedAt(it)).render()) }
        loaded.entries.forEach { add(entryLine(it.boundary)) }
        if (loaded.sinceMs == null) add(NOT_STARTED)
        add(RULE)
    }

    internal fun clock(readings: List<ClockReading>?, logSteps: List<UncheckedCalls.LogStep>): List<String> = buildList {
        add(CLOCK_HEADING)
        if (readings == null) { add(UNREADABLE); add(RULE); return@buildList }
        val evidence = ClockSteps.fromReadings(readings)
        evidence.steps.takeLast(MAX_CLOCK_LINES).forEach {
            add(SafeLine.of(DecisionLines.CLOCK_STEP_BACK, Arg.ms(it.stepMs), Arg.count(it.bootCount.coerceAtLeast(0))).render())
        }
        evidence.unshut.takeLast(MAX_CLOCK_LINES).forEach {
            add(SafeLine.of(DecisionLines.CLOCK_NO_SHUTDOWN, Arg.count(it.bootCount.coerceAtLeast(0)), lastReadingAt(it.lastReadingWallMs)).render())
        }
        logSteps.takeLast(MAX_CLOCK_LINES).forEach {
            add(SafeLine.of(DecisionLines.CLOCK_CALL_LOG_BACK, Arg.ms(it.stepMs), callAt(it.olderCallAt), callAt(it.newerCallAt)).render())
        }
        if (size == 1) add(SafeLine.of(DecisionLines.CLOCK_NONE).render())
        add(RULE)
    }

    private fun entryLine(b: ExpectBoundary): String {
        val s = b.state ?: return SafeLine.of(DecisionLines.HISTORY_ENTRY_UNKNOWN).render()
        return SafeLine.of(
            if (b.late) DecisionLines.HISTORY_ENTRY_LATE else DecisionLines.HISTORY_ENTRY,
            changedAt(b.wallMs), Arg.count(b.bootCount.coerceAtLeast(0)), onOff(s.master), onOff(s.carrier), onOff(s.autoIn), onOff(s.autoOut),
        ).render()
    }

    private fun onOff(b: Boolean): Arg = Arg.line(SafeLine.of(if (b) DecisionLines.PHONE_ON else DecisionLines.PHONE_OFF))

    private fun changedAt(ms: Long): Arg = Arg.line(SafeLine.of(DecisionLines.CHANGED_AT, Arg.epochMs(ms)))

    private fun lastReadingAt(ms: Long): Arg = Arg.line(SafeLine.of(DecisionLines.LAST_READING_AT, Arg.epochMs(ms)))

    private fun callAt(ms: Long): Arg = Arg.line(SafeLine.of(DecisionLines.CALL_AT, Arg.epochMs(ms)))

    private const val MAX_CLOCK_LINES = 10
    private const val UNREADABLE = "could not be read"
    private const val NOT_STARTED = "no history yet"
    private const val RULE = "==========================================="
}
