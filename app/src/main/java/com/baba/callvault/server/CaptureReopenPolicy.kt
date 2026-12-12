/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Whether a carrier call is up, for the direct capture's reopen and its dead-span fill (BabApps #569, design §2.1). Nothing is
 * opened and nothing is filled outside a call: a record opened after hang-up, or beside a VoIP call, is the capture this app
 * must never make (no second voice capture; #522).
 *
 * - `MODE_IN_CALL`: a call is up.
 * - `MODE_NORMAL` / `MODE_RINGTONE`: the call has ended for this session for good, but only AFTER `IN_CALL` was seen. Before that it is
 *   "not yet" (the session started at ring time): no open, no fill, and the reads go on.
 * - `MODE_IN_COMMUNICATION`: allowed only when the session has a composite (the #393 Wi-Fi-call switch is on: a carrier Wi-Fi call
 *   sits in this mode), `IN_CALL` was seen, and every mode read since has been continuous. Any missing read breaks the continuity
 *   (an unreadable mode, a read that came more than [MAX_READ_GAP_MS] after the last one, another mode); only `IN_CALL` restores it.
 *   Without a composite the gate is `IN_CALL` only.
 * - unreadable (null): no open, no fill.
 */
internal class CallModeGate(private val hasComposite: Boolean) {

    enum class Verdict { OPEN, NOT_YET, ENDED, UNKNOWN, OTHER_MODE }

    /** True once a read said `MODE_IN_CALL`. */
    var inCallSeen = false
        private set

    /** True once the call ended for this session; never cleared. */
    var ended = false
        private set

    /** The last mode read (null = unreadable or none yet), for the line that says why nothing was opened. */
    var lastMode: Int? = null
        private set

    private var continuous = false
    private var lastReadMs: Long? = null

    /** A read made elsewhere (the mode cache) said `IN_CALL` at some point: the call was up. It does not make the reads continuous. */
    fun noteInCallSeen() { inCallSeen = true }

    fun observe(mode: Int?, nowMs: Long): Verdict {
        val last = lastReadMs
        lastReadMs = nowMs
        if (hasComposite && last != null && nowMs - last > MAX_READ_GAP_MS) continuous = false
        lastMode = mode
        if (ended) return Verdict.ENDED
        return when (mode) {
            null -> { continuous = false; Verdict.UNKNOWN }
            CallMode.IN_CALL -> { inCallSeen = true; continuous = true; Verdict.OPEN }
            CallMode.NORMAL, CallMode.RINGTONE -> if (inCallSeen) { ended = true; Verdict.ENDED } else Verdict.NOT_YET
            CallMode.IN_COMMUNICATION -> if (hasComposite && inCallSeen && continuous) Verdict.OPEN else Verdict.OTHER_MODE
            else -> { continuous = false; Verdict.OTHER_MODE }
        }
    }

    /** The words the always-on line gives for a refused attempt (numbers and fixed words only). */
    fun why(verdict: Verdict): String = when (verdict) {
        Verdict.OPEN -> "open"
        Verdict.ENDED -> "call-ended"
        Verdict.UNKNOWN -> "mode-unknown"
        Verdict.NOT_YET -> "not-in-call(mode=${lastMode ?: "?"})"
        Verdict.OTHER_MODE -> "not-in-call(mode=${lastMode ?: "?"})"
    }

    companion object {
        /** Reads come about once a second; a read this long after the last one means reads were missed in between. */
        const val MAX_READ_GAP_MS = 3_000L
    }
}

/**
 * When the direct capture may reopen a dead record, and how long it waits first (BabApps #569, design §2.2). Pure: the reader owns the
 * clock and the parking. Back-off after a death: a burst of [BURST_ATTEMPTS] attempts, then slow probes for as long as the call is up.
 */
internal class CaptureReopenPolicy {

    private var attemptsUsed = 0
    private var probesDone = 0
    private var segmentStartMs = -1L
    private var lastSegmentHealthy = false

    /** The record that was just installed (or the first one) started its segment. */
    fun segmentStarted(nowMs: Long) { segmentStartMs = nowMs }

    /** A reopened record has not proved itself: until it gives real audio, a death of it never counts as a healthy segment (BabApps #569 round 2). */
    fun segmentUnproven() { segmentStartMs = -1L }

    /**
     * The record died at [nowMs]. A segment that ran [HEALTHY_SEGMENT_MS] or more gives the whole budget back (#263: a lifetime budget
     * lost a long call to four early deaths); a short one leaves it as it was, so flapping goes on to the slow probes.
     */
    fun died(nowMs: Long) {
        lastSegmentHealthy = segmentStartMs >= 0 && nowMs - segmentStartMs >= HEALTHY_SEGMENT_MS
        if (lastSegmentHealthy) { attemptsUsed = 0; probesDone = 0 }
    }

    /** True while the burst budget is spent and the next attempt is a slow probe. */
    val isProbeNext: Boolean get() = attemptsUsed >= BURST_ATTEMPTS

    /** How long to wait before the next attempt (not yet counted). */
    fun nextWaitMs(): Long {
        if (attemptsUsed >= BURST_ATTEMPTS) return PROBE_WAITS_MS[minOf(probesDone, PROBE_WAITS_MS.size - 1)]
        if (attemptsUsed == 0) return if (lastSegmentHealthy) 0L else FIRST_WAIT_MS
        return SECOND_WAIT_MS shl (attemptsUsed - 1)
    }

    /** An open was really attempted (a refused gate is not an attempt). */
    fun attemptMade() { if (attemptsUsed >= BURST_ATTEMPTS) probesDone++ else attemptsUsed++ }

    /** 1-based number of the attempt just made within the burst, or [BURST_ATTEMPTS] once probing. */
    val burstAttemptsUsed: Int get() = minOf(attemptsUsed, BURST_ATTEMPTS)

    companion object {
        const val DEATH_ERROR_READS = 5

        /** A failed read parks this long: about one chunk (21.3 ms), well inside the ring of 80 ms or more. */
        const val FAILED_READ_PARK_MS = 20L

        /** A run of reads that return 0 this long is suspect (one reopen for the run, not counted against the budget). */
        const val ZERO_RUN_SUSPECT_MS = 2_000L
        const val BURST_ATTEMPTS = 5
        const val FIRST_WAIT_MS = 400L
        const val SECOND_WAIT_MS = 800L

        /** A segment this long counts as healthy and gives the budget back. */
        const val HEALTHY_SEGMENT_MS = 30_000L

        /** The mode is read, and a dead span accrues, at most this often. */
        const val TICK_MS = 1_000L

        /**
         * The slow probes after the burst budget: 30 s, 60 s, then every 120 s for as long as the call is up.
         *
         * Why 120 s (fixer checklist 16, "assume the precondition never clears"): a record that can never be reopened for a 60-minute call
         * makes 5 burst attempts in the first 12.4 s, then probes at +30 s and +60 s, then one every 120 s: about 36 opens in the hour
         * (arithmetic: 5 + 2 + 29). Each open is a few ms of binder work and happens only while the call mode says a call is up (the gate;
         * none after hang-up), nothing else is woken by a failure, nothing is held between probes, and every attempt writes a keyed line.
         * A shorter ceiling would open the mic more often for nothing; a longer one would leave the second half of a long call silent
         * after an audioserver restart that took minutes.
         */
        val PROBE_WAITS_MS = longArrayOf(30_000L, 60_000L, 120_000L)
    }
}

/**
 * A dead span being filled as silence while the call is up (design §2.3). [take] hands out the frames since the last take in pieces
 * of at most one tick, so a span that built up while the mode could not be read goes in as small entries, never as one block.
 * [owePad] records frames already pushed ahead of the span (the composite's padded slot): they are subtracted from the next frames,
 * and what is left over is carried into the following takes, so the frame total stays exact.
 */
internal class DeadSpan(private var fromMs: Long, private val rate: Int = DirectCaptureConfig.SAMPLE_RATE) {

    private var padOwed = 0L

    /** Total frames handed out so far (net of the pad). */
    var framesGiven = 0L
        private set

    /** Total milliseconds covered so far. */
    var coveredMs = 0L
        private set

    val startMs: Long get() = fromMs - coveredMs

    fun owePad(frames: Long) { padOwed += frames.coerceAtLeast(0L) }

    /** Frames still owed to the pad (not yet subtracted from a take). */
    val padStillOwed: Long get() = padOwed

    /** The silence since the last take up to [nowMs], as pieces of at most [CaptureReopenPolicy.TICK_MS] each; empty when no time passed. */
    fun take(nowMs: Long): List<Long> {
        var spanMs = (nowMs - fromMs).coerceAtLeast(0L)
        if (spanMs == 0L) return emptyList()
        fromMs = nowMs
        coveredMs += spanMs
        val pieces = ArrayList<Long>()
        while (spanMs > 0L) {
            val pieceMs = minOf(spanMs, CaptureReopenPolicy.TICK_MS)
            spanMs -= pieceMs
            val frames = pieceMs * rate / 1000L
            val net = (frames - padOwed).coerceAtLeast(0L)
            padOwed = (padOwed - frames).coerceAtLeast(0L)
            if (net > 0L) { pieces += net; framesGiven += net }
        }
        return pieces
    }
}
