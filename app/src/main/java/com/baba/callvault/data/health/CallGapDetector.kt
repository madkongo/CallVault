/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

/** One call as the system call log reports it. Android types deliberately absent so this stays testable. */
data class CallLogEntry(
    val startedAt: Long,
    val durationSeconds: Long,
    val isIncoming: Boolean,
    val label: String?,
    /** The call log's own row id (_ID), which follows the order the rows were written in; -1 when not read. */
    val rowId: Long = -1L,
    /**
     * The number the log holds for the call, read only by the bounded window read of the unlock count (null: not read, or the log holds none).
     * Kept in memory for the one judgement; never logged, never stored.
     */
    val number: String? = null,
    /** The log's `NUMBER_PRESENTATION` (1 allowed, 2 restricted, 3 unknown, 4 payphone); [PRESENTATION_NOT_READ] when the row was read without it. */
    val presentation: Int = PRESENTATION_NOT_READ,
) {
    companion object { const val PRESENTATION_NOT_READ = -1 }
}

/** A call that should have been recorded and that CallVault never observed. */
data class CallGap(val startedAt: Long, val label: String?)

/** A call the sweep could not judge, final: [why] says what made it so. */
data class NotJudgedCall(val startedAt: Long, val isIncoming: Boolean, val why: NotJudgedWhy)

/** A call whose judgement waits for a read that failed this sweep; the watermark never passes it. */
data class PendingCall(val startedAt: Long, val isIncoming: Boolean, val why: ReadFailure)

/** What failed to read, so a sweep that kept a call pending can say so. */
enum class ReadFailure { HISTORY }

/**
 * The sweep's answer. [unobservedRead] counts the calls that were looked at after the floor and the observed matches (design W3-G12
 * §3.2, "judge only unobserved calls"); the verdict counts add up to it.
 */
data class SweepResult(
    val gaps: List<CallGap>,
    val newWatermark: Long,
    val notJudged: List<NotJudgedCall> = emptyList(),
    val pending: List<PendingCall> = emptyList(),
    val unobservedRead: Int = 0,
    val expectedCount: Int = 0,
    val notExpectedCount: Int = 0,
)

/**
 * Finds calls CallVault never saw — the daemon-dead case, which produces no end-of-call event and so
 * cannot be caught by outcome recording alone.
 *
 * The join is on "did we observe this call", never "does a file exist": a user who deletes recordings
 * must not manufacture failures. Two refusals matter more than the matching itself — a call the ring
 * is too short to remember is not judged, and neither is one below the answer floor.
 *
 * How far back judging reaches (the floor) depends on whether the ring has ever evicted anything:
 *  - ring at capacity ([ringCapacity]) → floor at the oldest remembered end, the eviction horizon.
 *    Older than that, "I cannot remember" must never render as "it failed".
 *  - ring below capacity → nothing has been evicted, so every call since [windowStart] (the start of
 *    the span this install has, as far as it knows, been continuously able to record in — see
 *    [SetupHealthStore.observationWindowStart]) is fully accounted for; an unobserved one in that
 *    window is a genuine gap, even with an empty ring. This is what stops a recorder that has been
 *    broken since day one — whose ring never fills — from staying silent forever: the person worst
 *    off is the one this feature must not go quiet for.
 *  - [windowStart] itself unknown (0) → judge nothing, exactly as before this floor existed.
 */
object CallGapDetector {

    /** Half-width of the window in which an observed end counts as the same call. */
    private const val TOLERANCE_MILLIS = GapExpectation.TOLERANCE_MS

    /** Answered calls shorter than this are ignored: the largest false-alarm source, and least useful. */
    private const val MIN_ANSWERED_SECONDS = 5L

    private const val MILLIS_PER_SECOND = 1_000L

    /** The sweep with the settings as they are NOW for both directions: the form before the settings history (G12-A2). */
    fun sweep(
        entries: List<CallLogEntry>,
        observedCallEnds: List<Long>,
        autoRecordIncoming: Boolean,
        autoRecordOutgoing: Boolean,
        watermark: Long,
        ringCapacity: Int,
        windowStart: Long
    ): SweepResult = sweep(
        entries, observedCallEnds,
        judge = { if (if (it.isIncoming) autoRecordIncoming else autoRecordOutgoing) GapVerdict.Expected else GapVerdict.NotExpected },
        watermark = watermark, ringCapacity = ringCapacity, windowStart = windowStart,
    )

    /**
     * The sweep with a judgement per UNOBSERVED call ([judge]: the settings of the call's time, G12-A2 design W3-G12 §3.2, N2-088).
     * A call is judged only when it was not observed (an observed one needs no expectation). A [GapVerdict.Pending] call keeps the
     * watermark below it, so the call log re-reads it at the next sweep; a [GapVerdict.NotJudged] call is final and may be passed.
     */
    fun sweep(
        entries: List<CallLogEntry>,
        observedCallEnds: List<Long>,
        judge: (CallLogEntry) -> GapVerdict,
        watermark: Long,
        ringCapacity: Int,
        windowStart: Long
    ): SweepResult {
        val newest = entries.maxOfOrNull { it.startedAt }?.coerceAtLeast(watermark) ?: watermark
        val oldestRemembered = observedCallEnds.minOrNull()

        val floor = when {
            // The ring is full: something has definitely been evicted, so anything older than its
            // oldest remembered end is unknowable and must not be judged.
            oldestRemembered != null && observedCallEnds.size >= ringCapacity -> oldestRemembered
            // The ring still has room: nothing has been evicted, so windowStart — if we know it —
            // is a true floor, reaching further back than the ring alone would allow.
            windowStart > 0L -> windowStart
            // Neither an eviction horizon nor a known start: nothing can be judged safely.
            else -> return SweepResult(emptyList(), newest)
        }

        val unobserved = entries
            .filter { it.startedAt > watermark }
            .filter { it.startedAt >= floor }
            .filter { it.durationSeconds >= MIN_ANSWERED_SECONDS }
            .filterNot { entry ->
                val expectedEnd = entry.startedAt + entry.durationSeconds * MILLIS_PER_SECOND
                observedCallEnds.any { end -> kotlin.math.abs(end - expectedEnd) <= TOLERANCE_MILLIS }
            }

        val gaps = mutableListOf<CallGap>()
        val notJudged = mutableListOf<NotJudgedCall>()
        val pending = mutableListOf<PendingCall>()
        var notExpected = 0
        for (entry in unobserved) {
            when (val verdict = judge(entry)) {
                GapVerdict.Expected -> gaps += CallGap(entry.startedAt, entry.label)
                GapVerdict.NotExpected -> notExpected++
                is GapVerdict.NotJudged -> notJudged += NotJudgedCall(entry.startedAt, entry.isIncoming, verdict.why)
                is GapVerdict.Pending -> pending += PendingCall(entry.startedAt, entry.isIncoming, verdict.why)
            }
        }
        // The watermark never passes a pending call: min(newest read entry, oldest pending - 1), and never below where it was.
        val held = pending.minOfOrNull { it.startedAt }?.let { (it - 1L).coerceAtLeast(watermark) }
        val newWatermark = if (held != null) minOf(newest, held) else newest
        return SweepResult(
            gaps = gaps, newWatermark = newWatermark, notJudged = notJudged, pending = pending,
            unobservedRead = unobserved.size, expectedCount = gaps.size, notExpectedCount = notExpected,
        )
    }
}
