/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** Whether every sample of a span said Telecom still had the managed call: all true, any false, or some unreadable and none false. */
internal enum class ManagedSpan { TRUE, FALSE, UNKNOWN }

/**
 * What the gate says about the span it was paused for, once a fresh IN_CALL (or an allowed IN_COMMUNICATION) ends it (a revoke, design §3.3).
 * [evidence] is E of the down span the resume ended (design D3, D7); [endOfFirstMs] is L as it stood when that down span began (null before the
 * first IN_CALL); [resumeSampleMs] is when the resuming sample finished.
 */
internal class GateResume(
    val managed: ManagedSpan,
    val wasEnded: Boolean,
    val pauseStartMs: Long,
    val evidence: ManagedSpan = managed,
    val endOfFirstMs: Long? = null,
    val resumeSampleMs: Long = pauseStartMs,
)

/** A sample's class for the missing-span rule (BabApps #569 r7, design D3): the call is shown up, may be up, or is shown down. */
internal enum class SampleClass { UP, MAYBE, DOWN }

/**
 * What the gate knows about the call being up, for marking time missing from the file (design D3), as the reader sees it at one act. [lastUpMs] is
 * L: nothing after it is marked unless the call is shown up again; null before the session's first IN_CALL. [upCount] counts UP samples, and
 * [upEvidence] is E of the down span the latest UP sample ended (TRUE when it ended none), so the held-back ledger is settled once per UP.
 */
internal class UpFacts(
    val lastUpMs: Long?,
    val firstInCallMs: Long?,
    val upCount: Int,
    val upEvidence: ManagedSpan,
    val blind: Boolean = false,
) {
    companion object { val NONE = UpFacts(null, null, 0, ManagedSpan.TRUE) }
}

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
    /** The up facts after this sample (design D3); the watch applies the blind rule at the act ([DirectModeWatch.upFacts]). */
    val up: UpFacts = UpFacts.NONE,
    /** E over the samples after L: what the down span says so far (TRUE when there is none). */
    val downEvidence: ManagedSpan = ManagedSpan.TRUE,
    /** The class of the last sample: a blind stretch after a DOWN sample leaves L frozen (design D3, r6 H1). */
    val lastClass: SampleClass? = null,
    /** True from the first DOWN sample after the last UP until the next UP. */
    val inDownSpan: Boolean = false,
    /** What the samples of the current pause said about Telecom's managed call (design D6); null when no pause is open. */
    val pauseManaged: ManagedSpan? = null,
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
    private val upTrack = UpTrack()

    /** What a sample taken at [startedAtMs] in [mode] must also read, given that the reader's demand is [demand] and a pre-open is waiting for it. */
    fun needs(mode: Int?, startedAtMs: Long, preopen: Boolean, demand: Boolean): Need {
        var managed = preopen
        var foreign = false
        if (inCallSeen) {
            val broken = !continuous || gapBreaks(startedAtMs)
            when (mode) {
                CallMode.IN_CALL -> Unit
                CallMode.IN_COMMUNICATION -> when {
                    hasComposite && broken -> { managed = true; foreign = true }
                    // D3(f): a refused record still needs call evidence to settle a missing span.
                    !hasComposite && demand && !ended -> managed = true
                    else -> Unit
                }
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
                resumeIfPaused(s)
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
        if (inCallSeen) upTrack.observe(classOf(m, managed), evidenceOf(m, managed), s)
        return state()
    }

    /** The sample's class (design D3), after the verdict it gave: IN_CALL and an allowed IN_COMMUNICATION are UP; RINGTONE is DOWN (D16). */
    private fun classOf(m: Int?, managed: Boolean?): SampleClass = when {
        m == CallMode.IN_CALL -> SampleClass.UP
        m == CallMode.IN_COMMUNICATION && verdict == Verdict.OPEN -> SampleClass.UP
        m == CallMode.RINGTONE -> SampleClass.DOWN
        managed == true -> SampleClass.UP
        managed == false -> SampleClass.DOWN
        m == CallMode.NORMAL -> SampleClass.DOWN
        m == CallMode.IN_COMMUNICATION && ended -> SampleClass.DOWN // another app's call after this one ended (r6 L1 route b)
        else -> SampleClass.MAYBE // another mode, or an unreadable one, with no answer from Telecom: no evidence is not DOWN (r6 H1)
    }

    /** What one sample says about a new call (design D3 E, D16): only `managed == false` shows one; RINGTONE or no answer leaves it unknown. */
    private fun evidenceOf(m: Int?, managed: Boolean?): ManagedSpan = when {
        managed == false -> ManagedSpan.FALSE
        m == CallMode.RINGTONE || managed == null -> ManagedSpan.UNKNOWN
        else -> ManagedSpan.TRUE
    }

    private fun inCommunication(s: ModeSample) {
        if (!inCallSeen || !hasComposite) { trackPause(s.witness?.managed); set(refused()); return }
        if (continuous) { resumeIfPaused(s); clearEndingKeepPause(); set(Verdict.OPEN); return }
        val w = s.witness
        val why = when {
            w?.managed != true -> "managed"
            w.foreignCallRecorder != false -> "foreign"
            w.voiceCommPlayer != false -> "player"
            else -> null
        }
        if (why == null) { resumeIfPaused(s); clearEndingKeepPause(); set(Verdict.OPEN); return }
        refusal = why
        set(refused(), whyText = if (why == "managed") null else "witness-refused($why)")
    }

    private fun normalOrRing(s: ModeSample, managed: Boolean?) {
        if (!inCallSeen) { set(Verdict.NOT_YET); return }
        val ring = s.mode == CallMode.RINGTONE
        // A RINGTONE may be a second call ringing beside a held one: it breaks the continuity and never lets a pause fill (design D16).
        if (managed != true || ring) continuous = false
        if (pauseSinceMs == null) { pauseSinceMs = s.startedAtMs; pauseManaged = ManagedSpan.TRUE }
        trackPause(managed, ring)
        if (managed != true) {
            count++
            if (count == 1) endingSinceMs = s.startedAtMs
        }
        val since = endingSinceMs
        if (ended || (count >= CaptureReopenPolicy.ENDED_CONFIRM_SAMPLES && since != null && s.startedAtMs - since >= CaptureReopenPolicy.ENDED_CONFIRM_MS)) {
            if (!ended) { ended = true; callEndedAtMs = upTrack.lastUpMs ?: lastInCallDoneMs }
            set(Verdict.ENDED)
        } else {
            set(Verdict.ENDING)
        }
    }

    private fun refused() = if (ended) Verdict.ENDED else Verdict.MODE_REFUSED

    private fun trackPause(managed: Boolean?, ring: Boolean = false) {
        if (pauseSinceMs == null) return
        pauseManaged = when {
            pauseManaged == ManagedSpan.FALSE || managed == false -> ManagedSpan.FALSE
            managed == null || ring -> ManagedSpan.UNKNOWN
            else -> pauseManaged
        }
    }

    private fun resumeIfPaused(s: ModeSample) {
        val since = pauseSinceMs ?: return
        resumes++
        lastResume = GateResume(pauseManaged, ended, since, UpTrack.worse(pauseManaged, upTrack.evidenceAtResume()), upTrack.lastUpMs, s.doneAtMs)
        pauseSinceMs = null
        pauseManaged = ManagedSpan.TRUE
    }

    private fun clearEnding() { clearEndingKeepPause(); callEndedAtMs = null }

    private fun clearEndingKeepPause() { count = 0; endingSinceMs = null; if (ended) { ended = false; callEndedAtMs = null } }

    private fun set(v: Verdict, whyText: String? = null) {
        verdict = v
        why = whyText ?: whyOf(v, mode)
    }

    fun state(): GateState = GateState(
        verdict, why, mode, inCallSeen, count, callEndedAtMs, witnessAnswered, resumes, lastResume, refusal,
        upTrack.facts(), upTrack.downEvidence, upTrack.lastClass, upTrack.inDown, pauseManaged.takeIf { pauseSinceMs != null },
    )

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
 * The one free look at a zero run (design §2.5): a run of reads that return 0 for [CaptureReopenPolicy.ZERO_RUN_SUSPECT_MS] earns one
 * reopen that does not count against the budget, spent only when a fresh read says a call is up. It comes back only after
 * [CaptureReopenPolicy.REARM_AUDIO_MS] of real audio frames since it was spent, never on a single good read.
 */
internal class FreeLook {
    private var spent = false
    private var audioSinceSpentMs = 0L

    /** True once per arming. */
    fun spend(): Boolean {
        if (spent) return false
        spent = true
        audioSinceSpentMs = 0L
        return true
    }

    fun audioDelivered(ms: Long) {
        if (!spent || ms <= 0L) return
        audioSinceSpentMs += ms
        if (audioSinceSpentMs >= CaptureReopenPolicy.REARM_AUDIO_MS) spent = false
    }
}

/**
 * When the direct capture may reopen a dead record, and how long it waits first (BabApps #569, design §2.2). Pure: the reader owns the
 * clock and the parking. Back-off after a death: a burst of [BURST_ATTEMPTS] attempts, then slow probes for as long as the call is up.
 */
internal class CaptureReopenPolicy {

    private var attemptsUsed = 0
    private var probesDone = 0
    private var segmentAudioMs = 0L
    private var lastSegmentHealthy = false

    /** A record was installed (or the first one): its segment has delivered no audio yet. */
    fun segmentStarted() { segmentAudioMs = 0L }

    /** Real audio from the record, in ms: only audio counts toward a healthy segment, never the wall clock (a record that opens and reads zeros proves nothing). */
    fun audioDelivered(ms: Long) { if (ms > 0L) segmentAudioMs += ms }

    /**
     * The record died. A segment that delivered [HEALTHY_SEGMENT_MS] or more of real audio gives the whole budget back (#263: a lifetime budget
     * lost a long call to four early deaths); a short one leaves it as it was, so flapping goes on to the slow probes.
     */
    fun died() {
        lastSegmentHealthy = segmentAudioMs >= HEALTHY_SEGMENT_MS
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

        /** Real audio the free zero-run look needs before it comes back (design §2.5): a ring that is not a call cannot use it up. */
        const val REARM_AUDIO_MS = 30_000L

        /** A kept record is read gently: 20 ms at first, then 250 ms once the run has lasted this long (design §4). */
        const val KEPT_FAST_MS = 1_000L
        const val KEPT_SLOW_MS = 250L

        /** A kept negative-code record read for this long is read once a second until the gate changes or the stop (design D8). */
        const val KEPT_SLOWER_AFTER_MS = 10_000L
        const val KEPT_SLOWEST_MS = 1_000L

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

    /** The span before [nowMs] is not one call's (design §3.3): it is NOT filled. Returns the milliseconds skipped. */
    fun skipTo(nowMs: Long): Long {
        val skipped = (nowMs - fromMs).coerceAtLeast(0L)
        fromMs = maxOf(fromMs, nowMs)
        return skipped
    }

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
