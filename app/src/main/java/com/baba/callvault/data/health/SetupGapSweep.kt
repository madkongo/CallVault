/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.repair.CaptureClock
import com.baba.callvault.system.storage.repair.ClockChangeLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines
import java.io.File

/**
 * One gap sweep (G12-A2, design W3-G12 §3.2, N2-088): the unobserved calls of the call log, each judged by the settings in force at
 * ITS time, with a read that failed keeping the call pending. [CallGapDetector.sweep] stays the pure matcher; this reads the history
 * and the clock evidence, hands the detector one verdict function, then tells what happened (the always-on lines and the unchecked
 * list). Runs off the main thread (Home's sweep on IO).
 */
class SetupGapSweep(
    private val history: ExpectationHistory,
    private val unchecked: UncheckedCalls,
    private val liveState: () -> ExpectState,
    private val takeReading: (ReadingKind) -> ClockReading,
    private val clockLog: () -> List<ClockChangeLog.Line>?,
    private val log: (SafeLine) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    fun run(entries: List<CallLogEntry>, facts: HealthFacts, windowStart: Long): SweepResult {
        val reading = takeReading(ReadingKind.SWEEP)
        runCatching { history.addReading(reading) }
        val loaded = loadOrSeed(reading)
        val logSteps = ClockSteps.fromCallLog(entries.filter { it.rowId >= 0 }.sortedBy { it.rowId })
        val judge: (CallLogEntry) -> GapVerdict = if (loaded == null) {
            { GapVerdict.Pending(ReadFailure.HISTORY) }
        } else expectationOf(loaded, logSteps).let { expectation -> { e -> expectation.judge(e.startedAt, e.isIncoming) } }
        val result = CallGapDetector.sweep(
            entries = entries, observedCallEnds = facts.observedCallEnds, judge = judge,
            watermark = facts.sweepWatermark, ringCapacity = SetupHealthStore.RING_SIZE, windowStart = windowStart,
        )
        tell(result)
        runCatching { unchecked.record(nowMs(), result, logSteps) }
        return result
    }

    /** The stored history; the first sweep before any seed seeds it from the live settings. Null when the preferences cannot be read. */
    private fun loadOrSeed(reading: ClockReading): ExpectationHistory.Loaded? = runCatching {
        var loaded = history.load()
        if (loaded.sinceMs == null) {
            history.seedIfAbsent(reading, liveState())
            loaded = history.load()
        }
        loaded
    }.getOrNull()?.takeIf { it.sinceMs != null }

    private fun expectationOf(loaded: ExpectationHistory.Loaded, logSteps: List<CallLogStep>): GapExpectation {
        val evidence = ClockSteps.fromReadings(mergeClockLog(loaded.readings))
        return GapExpectation(
            sinceMs = loaded.sinceMs ?: 0L, boundaries = loaded.entries.map { it.boundary },
            steps = evidence.steps + logSteps.map { it.step }, unshut = evidence.unshut,
        )
    }

    /** TIME_CHANGED lines, when readable, are extra readings; unreadable or torn lines add nothing (the app's own readings decide). */
    private fun mergeClockLog(own: List<ClockReading>): List<ClockReading> {
        val extra = runCatching { clockLog() }.getOrNull().orEmpty().map { ClockReading(it.wallMs, it.elapsedMs, it.bootCount, ReadingKind.SWEEP) }
        if (extra.isEmpty() || (own + extra).any { it.bootCount < 0 }) return own
        return (own + extra).sortedWith(compareBy({ it.bootCount }, { it.elapsedMs }))
    }

    private fun tell(result: SweepResult) {
        if (result.unobservedRead == 0 && result.pending.isEmpty()) return
        val ambiguous = result.notJudged.count { it.why == NotJudgedWhy.AMBIGUOUS }
        val before = result.notJudged.count { it.why == NotJudgedWhy.BEFORE_HISTORY }
        val evidence = result.notJudged.size - ambiguous - before
        val read = Arg.count(result.unobservedRead)
        val expected = Arg.count(result.expectedCount)
        val notExpected = Arg.count(result.notExpectedCount)
        val notJudged = Arg.count(result.notJudged.size)
        log(
            if (result.pending.isEmpty()) {
                SafeLine.of(
                    DecisionLines.GAP_SWEEP, read, expected, notExpected, notJudged,
                    Arg.count(ambiguous), Arg.count(before), Arg.count(evidence), Arg.count(0),
                )
            } else {
                SafeLine.of(
                    DecisionLines.GAP_SWEEP_PENDING, read, expected, notExpected, notJudged,
                    Arg.count(ambiguous), Arg.count(before), Arg.count(evidence), Arg.count(result.pending.size), Arg.code(result.pending.first().why),
                )
            },
        )
        result.gaps.forEach { log(SafeLine.of(DecisionLines.GAP_ONE, callAt(it.startedAt))) }
        val lines = result.notJudged.map { SafeLine.of(DecisionLines.GAP_NOT_JUDGED, callAt(it.startedAt), direction(it.isIncoming), Arg.code(it.why)) } +
            result.pending.map { SafeLine.of(DecisionLines.GAP_PENDING_ONE, callAt(it.startedAt), direction(it.isIncoming), Arg.code(it.why)) }
        lines.take(MAX_CALL_LINES).forEach(log)
    }

    /** `callAt=<epoch>`: the one form of a call's stamp the redactor keeps (a key ending in At and 13 digits). */
    private fun callAt(startedAt: Long): Arg = Arg.line(SafeLine.of(DecisionLines.CALL_AT, Arg.epochMs(startedAt)))

    private fun direction(incoming: Boolean): Arg =
        Arg.line(SafeLine.of(if (incoming) DecisionLines.PHONE_DIR_IN else DecisionLines.PHONE_DIR_OUT))

    companion object {
        /** At most this many not-judged or pending calls get a line per sweep. */
        const val MAX_CALL_LINES = 10

        /** The sweep as the app runs it: real preferences, the real clock and the always-on log. */
        fun forApp(context: Context, liveState: () -> ExpectState): SetupGapSweep {
            val app = context.applicationContext
            return SetupGapSweep(
                history = ExpectationHistory.of(app), unchecked = UncheckedCalls.of(app), liveState = liveState,
                takeReading = { kind -> ClockReading(System.currentTimeMillis(), SystemClock.elapsedRealtime(), CaptureClock.cachedBootCount() ?: CaptureClock.bootCount(app), kind) },
                clockLog = { ClockChangeLog.read(File(app.filesDir, ClockChangeLog.DIR)) },
                log = { CallEndLog.decision(app, it) },
            )
        }
    }
}
