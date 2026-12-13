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
internal class LegacyModeGate(private val hasComposite: Boolean) {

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

/** Whether every sample of a span said Telecom still had the managed call: all true, any false, or some unreadable and none false. */
internal enum class ManagedSpan { TRUE, FALSE, UNKNOWN }

/** What the gate says about the span it was paused for, once a fresh IN_CALL (or an allowed IN_COMMUNICATION) ends it (a revoke, design §3.3). */
internal class GateResume(val managed: ManagedSpan, val wasEnded: Boolean, val pauseStartMs: Long)

/** What the gate knew after its last sample: immutable, published with the sample (design §1.4). */
internal class GateState(
    val verdict: CallModeGate.Verdict,
    /** The fixed words an always-on line gives for this verdict (numbers and fixed words only). */
    val why: String,
    val mode: Int?,
    val inCallSeen: Boolean,
    val endingCount: Int,
    /** The `doneAt` of the last IN_CALL sample once the call is confirmed ended; null before, and again after a revoke. */
    val callEndedAtMs: Long?,
    /** True once any sample of this session carried a non-null `managed` answer (rule W-d'). */
    val witnessAnswered: Boolean,
    /** How many times a pause ended in an open (a revoke). */
    val resumes: Int,
    val lastResume: GateResume?,
    /** Set when a witness rule (W-c) refused an open: `managed`, `foreign` or `player`. */
    val witnessRefusal: String?,
)

/**
 * Whether a carrier call is up, for the direct capture's reopen and its dead-span fill (BabApps #569 r4, design §1.5 and §1.6). Fed by the mode
 * watch's thread only; it is not thread-safe, and its readers see [GateState] copies. Nothing is opened and nothing is filled outside a call.
 *
 * Verdicts: OPEN (a call is up), NOT_YET (the session started at ring; no IN_CALL yet), ENDING (a NORMAL or RINGTONE after IN_CALL, not yet
 * confirmed), ENDED (confirmed: [CaptureReopenPolicy.ENDED_CONFIRM_SAMPLES] samples over [CaptureReopenPolicy.ENDED_CONFIRM_MS] that Telecom did
 * not call managed) and MODE_REFUSED (a mode this app may not reopen in).
 *
 * The witness rules, applied to each sample:
 * - **W-a** a flicker (a NORMAL/RINGTONE, unreadable or other sample after IN_CALL) keeps the continuity only if its `managed` is true; a read
 *   gap of more than [MAX_READ_GAP_MS] always breaks it.
 * - **W-b** the ending count advances on a NORMAL/RINGTONE only when `managed != true`.
 * - **W-c** IN_COMMUNICATION after a break is OPEN only with `managed == true` and no foreign recorder and no foreign player, from one sample.
 *   Without a break (a composite session) it is OPEN as before; without a composite it is never OPEN.
 */
internal class CallModeGate(private val hasComposite: Boolean) {

    enum class Verdict { OPEN, NOT_YET, ENDING, ENDED, MODE_REFUSED }

    /** What the next read must also read (design §1.2: only when a rule needs it). */
    class Need(val managed: Boolean, val foreign: Boolean)

    private var inCallSeen = false
    private var continuous = false
    private var lastStartedMs: Long? = null
    private var lastInCallDoneMs: Long? = null
    private var count = 0
    private var endingSinceMs: Long? = null
    private var ended = false
    private var callEndedAtMs: Long? = null
    private var pauseSinceMs: Long? = null
    private var pauseManaged = ManagedSpan.TRUE
    private var witnessAnswered = false
    private var resumes = 0
    private var lastResume: GateResume? = null
    private var verdict = Verdict.NOT_YET
    private var mode: Int? = null
    private var why = whyOf(Verdict.NOT_YET, null)
    private var refusal: String? = null

    /** What a sample taken at [startedAtMs] in [mode] must also read, given that the reader's demand is [demand] and a pre-open is waiting for it. */
    fun needs(mode: Int?, startedAtMs: Long, preopen: Boolean, demand: Boolean): Need {
        var managed = preopen
        var foreign = false
        if (inCallSeen) {
            val broken = !continuous || gapBreaks(startedAtMs)
            when (mode) {
                CallMode.IN_CALL -> Unit
                CallMode.IN_COMMUNICATION -> if (hasComposite && broken) { managed = true; foreign = true }
                else -> managed = true
            }
            if (ended && !demand && !preopen) managed = false
            if (preopen && mode == CallMode.IN_COMMUNICATION && hasComposite && broken) foreign = true
        }
        return Need(managed, foreign)
    }

    private fun gapBreaks(startedAtMs: Long): Boolean = lastStartedMs?.let { startedAtMs - it > MAX_READ_GAP_MS } ?: false

    fun observe(s: ModeSample): GateState {
        val managed = s.witness?.managed
        if (managed != null) witnessAnswered = true
        if (inCallSeen && gapBreaks(s.startedAtMs)) continuous = false
        lastStartedMs = s.startedAtMs
        refusal = null
        val m = s.mode
        if (m != null) mode = m
        when (m) {
            null -> {
                if (inCallSeen && managed != true) continuous = false
                trackPause(managed)
            }
            CallMode.IN_CALL -> {
                resumeIfPaused()
                inCallSeen = true; continuous = true
                clearEnding()
                lastInCallDoneMs = s.doneAtMs
                set(Verdict.OPEN)
            }
            CallMode.IN_COMMUNICATION -> inCommunication(s)
            CallMode.NORMAL, CallMode.RINGTONE -> normalOrRing(s, managed)
            else -> {
                if (inCallSeen) { continuous = false; count = 0; endingSinceMs = null }
                set(if (ended) Verdict.ENDED else Verdict.MODE_REFUSED)
            }
        }
        return state()
    }

    private fun inCommunication(s: ModeSample) {
        if (!inCallSeen || !hasComposite) { set(refused()); return }
        if (continuous) { resumeIfPaused(); clearEndingKeepPause(); set(Verdict.OPEN); return }
        val w = s.witness
        val why = when {
            w?.managed != true -> "managed"
            w.foreignCallRecorder != false -> "foreign"
            w.voiceCommPlayer != false -> "player"
            else -> null
        }
        if (why == null) { resumeIfPaused(); clearEndingKeepPause(); set(Verdict.OPEN); return }
        refusal = why
        set(refused(), whyText = if (why == "managed") null else "witness-refused($why)")
    }

    private fun normalOrRing(s: ModeSample, managed: Boolean?) {
        if (!inCallSeen) { set(Verdict.NOT_YET); return }
        if (managed != true) continuous = false
        if (pauseSinceMs == null) { pauseSinceMs = s.startedAtMs; pauseManaged = ManagedSpan.TRUE }
        trackPause(managed)
        if (managed != true) {
            count++
            if (count == 1) endingSinceMs = s.startedAtMs
        }
        val since = endingSinceMs
        if (ended || (count >= CaptureReopenPolicy.ENDED_CONFIRM_SAMPLES && since != null && s.startedAtMs - since >= CaptureReopenPolicy.ENDED_CONFIRM_MS)) {
            if (!ended) { ended = true; callEndedAtMs = lastInCallDoneMs }
            set(Verdict.ENDED)
        } else {
            set(Verdict.ENDING)
        }
    }

    private fun refused() = if (ended) Verdict.ENDED else Verdict.MODE_REFUSED

    private fun trackPause(managed: Boolean?) {
        if (pauseSinceMs == null) return
        pauseManaged = when {
            pauseManaged == ManagedSpan.FALSE || managed == false -> ManagedSpan.FALSE
            managed == null -> ManagedSpan.UNKNOWN
            else -> pauseManaged
        }
    }

    private fun resumeIfPaused() {
        val since = pauseSinceMs ?: return
        resumes++
        lastResume = GateResume(pauseManaged, ended, since)
        pauseSinceMs = null
        pauseManaged = ManagedSpan.TRUE
    }

    private fun clearEnding() { clearEndingKeepPause(); callEndedAtMs = null }

    private fun clearEndingKeepPause() { count = 0; endingSinceMs = null; if (ended) { ended = false; callEndedAtMs = null } }

    private fun set(v: Verdict, whyText: String? = null) {
        verdict = v
        why = whyText ?: whyOf(v, mode)
    }

    fun state(): GateState = GateState(verdict, why, mode, inCallSeen, count, callEndedAtMs, witnessAnswered, resumes, lastResume, refusal)

    companion object {
        /** Reads come about once a second; a sample this long after the last one means reads were missed in between (a gap has no samples). */
        const val MAX_READ_GAP_MS = 3_000L

        /** The words an always-on line gives for [verdict] (numbers and fixed words only). */
        fun whyOf(verdict: Verdict, mode: Int?): String = when (verdict) {
            Verdict.OPEN -> "open"
            Verdict.ENDED -> "call-ended"
            Verdict.ENDING -> "call-ending(mode=${mode ?: "?"})"
            Verdict.NOT_YET -> "not-yet(mode=${mode ?: "?"})"
            Verdict.MODE_REFUSED -> "mode-refused(mode=${mode ?: "?"})"
        }
    }
}

/**
 * Rule W-d' (design §1.5): every pre-open, in every mode, also needs `managed != false` from its own sample. A null refuses once the witness has
 * answered in this session (a transient failure on a phone where it works), for at most [WITNESS_NULL_WAIT_MS]; it passes while the witness has
 * never answered (Telecom refuses this host: refusing would mean this phone never reopens), and the mode rule decides.
 */
internal object PreopenCheck {
    /** How long a null from a witness that has answered before refuses, before the mode rule decides alone. */
    const val WITNESS_NULL_WAIT_MS = 120_000L

    enum class Result { ALLOW, REFUSE_FALSE, WAIT_NULL, ALLOW_NEVER_ANSWERED, ALLOW_NULL_TIMEOUT }

    /** [nullWaitedMs]: how long this wait for the witness has lasted so far (0 at its first refusal). */
    fun decide(f: ModeAnswer.Fresh, nullWaitedMs: Long): Result {
        return when (f.witness?.managed) {
            true -> Result.ALLOW
            false -> Result.REFUSE_FALSE
            null -> when {
                !f.state.witnessAnswered -> Result.ALLOW_NEVER_ANSWERED
                nullWaitedMs >= WITNESS_NULL_WAIT_MS -> Result.ALLOW_NULL_TIMEOUT
                else -> Result.WAIT_NULL
            }
        }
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

        /** The call is confirmed ended after this many NORMAL/RINGTONE samples that Telecom did not call managed, over [ENDED_CONFIRM_MS]. */
        const val ENDED_CONFIRM_SAMPLES = 4
        const val ENDED_CONFIRM_MS = 3_000L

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
