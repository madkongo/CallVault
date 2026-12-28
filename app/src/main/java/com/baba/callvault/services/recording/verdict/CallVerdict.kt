/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.data.health.UnverifiedReason

/**
 * The one place a finished call is judged (BabApps #432), for every capture path. Pure: it reads only [CallFacts].
 *
 * Owner rules it enforces:
 *  - Recording is binary: a lost side is a failure, never rescued with a mic-only file.
 *  - A channel of exact zeros for the whole of a connected two-channel call is a lost side, unless a mute or hold covered it.
 *  - Microphone access blocked plus zeros names the cause, whatever the threshold.
 *  - "Verified" only when the file was finished cleanly, the levels were measured, and the call connected.
 *
 * Every rule that fires on audio fires on EXACT zeros or on a parsed system state, never on loudness.
 */
object CallVerdict {

    /** Below this a file is a container header and not a recording (the 98-byte stubs of August 2026). */
    const val MIN_PLAUSIBLE_BYTES = 1_024L

    /** A span shorter than this is not judged: a call dropped after a moment may legitimately hold nothing. */
    const val MIN_JUDGED_MS = 5_000L

    /** A zero stretch this long while Microphone access was blocked names the toggle. */
    const val MIC_ZERO_RUN_MS = 2_000L

    /** Samples of a mute, hold or reading are seconds apart: this much slack when comparing them with a stretch. */
    const val SLACK_MS = 6_000L

    /** A silent tail this long (or [PART_SILENT_SHARE_PERCENT] of the judged span) that never came back is a lost capture. */
    const val PART_SILENT_MS = 30_000L
    const val PART_SILENT_SHARE_PERCENT = 20

    /** A dropped tail longer than this is a failed (part-silent) recording; a shorter one leaves the call unverified. */
    const val DROPPED_TAIL_FAIL_MS = 2_000L

    private const val WINDOW = CaptureLevelTrack.WINDOW_MS

    fun judge(f: CallFacts): CallOutcome {
        // 1-3: the file itself.
        if (f.handoffEnded) return CallOutcome.Failed(when {
            f.finish == FinishState.FAILED_RAW_KEPT -> FailureReason.HANDOFF_UNFINISHED
            f.sizeBytes == 0L -> FailureReason.EMPTY_FILE
            f.finish != FinishState.FINALISED || f.sizeBytes < MIN_PLAUSIBLE_BYTES -> FailureReason.HANDOFF_UNFINISHED
            else -> FailureReason.HANDOFF_ENDED
        })
        if (f.daemonLost) return CallOutcome.Failed(FailureReason.DAEMON_DIED)
        if (f.finish == FinishState.FAILED_RAW_KEPT) return CallOutcome.Failed(FailureReason.NO_AUDIO)
        if (f.sizeBytes <= 0L) return CallOutcome.Failed(FailureReason.EMPTY_FILE)
        if (f.sizeBytes < MIN_PLAUSIBLE_BYTES) {
            return if (f.connection == Connection.No) CallOutcome.NotConnected else CallOutcome.Failed(FailureReason.NO_AUDIO)
        }
        // 4: a call that never connected is not a failed recording.
        if (f.connection == Connection.No) return CallOutcome.NotConnected

        val track = f.track
        val audio = when {
            // A record decoded from a lossy file (§2e, correction 6): only "heard" or "no sound" is read from it.
            track != null && f.trackLossy -> lossyVerdict(f, track)
            track != null -> audioVerdict(f, track)
            else -> legacyVerdict(f)
        }
        if (audio != null) return audio

        // Round 2 (B1-3): a tail the drain had to drop is lost audio, never "recorded": above the threshold a failure, below it unverified.
        if (f.droppedTailMs > DROPPED_TAIL_FAIL_MS) return CallOutcome.Failed(FailureReason.PART_SILENT, "tail dropped")

        // 10: the app-call capture's own far-side check. A LATE start (BabApps #500) must also PROVE its far side.
        if (f.voip?.farHeard == false || lateFarUnproven(f, track)) return CallOutcome.Failed(FailureReason.ONE_SIDED)

        // 11: nothing failed, but is there proof it worked?
        return when {
            // A capture thread that died ended the capture early (BabApps #185, C38): the record covers only what was captured, never "Verified".
            f.captureThreadDied -> CallOutcome.Unverified(UnverifiedReason.CAPTURE_FAULT)
            // A dropped end of the call (> 0), or one that could not be known (< 0): never Verified (round 3, N2).
            f.droppedTailMs != 0L -> CallOutcome.Unverified(UnverifiedReason.FINISH_UNFINALISED)
            f.finish == FinishState.UNFINALISED -> CallOutcome.Unverified(UnverifiedReason.FINISH_UNFINALISED)
            f.finish == FinishState.UNKNOWN -> CallOutcome.Unverified(UnverifiedReason.FINISH_UNKNOWN)
            track == null -> CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED)
            // Heard, but the exact-zero rules (a side lost, Microphone access, a silent tail) cannot run on a decoded file.
            f.trackLossy -> CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED)
            // A takeover resumed the recording after a gap: seconds of the call are not in the file, so it is never "Verified" (r2 H3). Every
            // failure rule above still wins; this only says the file is incomplete, not that anything is wrong with the set-up.
            f.retryWindows.isNotEmpty() || track.gapWindows(0, track.windows) > 0 -> CallOutcome.Unverified(UnverifiedReason.GAP_RESUMED)
            track.truncated -> CallOutcome.Unverified(UnverifiedReason.TRUNCATED)
            f.connection !is Connection.Yes -> CallOutcome.Unverified(UnverifiedReason.CONNECTION_UNKNOWN)
            else -> CallOutcome.Verified
        }
    }

    /**
     * BabApps #500: a recording started by a recorder that connected after the call began holds the far side only if its capture
     * policy was armed before the call's audio track. That cannot be known from the start, so the end proves it, by what the call
     * itself measured: the recorder answered "far party heard: yes", or the level record has sound on the far channel (channel 1,
     * app-call layout). Neither is one-sided (owner rule: both sides or a failure, never a quiet near-only success). Unknown is not proof.
     */
    private fun lateFarUnproven(f: CallFacts, track: CaptureLevelTrack?): Boolean {
        val voip = f.voip ?: return false
        if (!voip.lateStart) return false
        if (voip.farMeasured && voip.farHeard == true) return false
        if (track != null && !f.trackLossy && track.channels == 2 && track.has(1, LevelClass.SOUND, windowFrom(f), track.windows)) return false
        return true
    }

    /**
     * A path that sent no record but still sent the older whole-call peak: a call that was silent from end to end is still named
     * (rule 6), instead of being left "not measured" (BabApps #432, round 2).
     */
    private fun legacyVerdict(f: CallFacts): CallOutcome? =
        if (f.connection is Connection.Yes && f.legacyLoudest in 0..LevelClass.DITHER_PEAK &&
            f.legacyMillis - f.judgedFromMs >= MIN_JUDGED_MS
        ) {
            CallOutcome.Failed(f.noSoundReason)
        } else {
            null
        }

    /**
     * Rule 6 only, for a record decoded from a lossy file (BabApps #432 §2e, brief correction 6): a codec can turn digital silence
     * into faint noise and adds priming, so rules 5, 7 and 9 (exact zeros) never run on it. A cut record is not judged silent.
     */
    private fun lossyVerdict(f: CallFacts, track: CaptureLevelTrack): CallOutcome? {
        val fromWindow = windowFrom(f)
        val toWindow = track.windows
        // A gap window is not measured: it is taken out of the judged span as audioVerdict does (r2 L3).
        val spanMs = ((toWindow - fromWindow).coerceAtLeast(0) - track.gapWindows(fromWindow, toWindow)).coerceAtLeast(0) * WINDOW.toLong()
        val judgeable = f.connection is Connection.Yes && !track.truncated
        return if (judgeable && spanMs >= MIN_JUDGED_MS && !heard(track, fromWindow, toWindow)) CallOutcome.Failed(f.noSoundReason) else null
    }

    /** Rules 5 to 9, which read the level record. Null when none of them fires. */
    private fun audioVerdict(f: CallFacts, track: CaptureLevelTrack): CallOutcome? {
        val fromWindow = windowFrom(f)
        val toWindow = track.windows
        // Gap windows (G02-D2) are not measured: they are taken out of the judged span as a muted or held span is, never silence, never sound.
        val spanMs = ((toWindow - fromWindow).coerceAtLeast(0) - track.gapWindows(fromWindow, toWindow)).coerceAtLeast(0) * WINDOW.toLong()
        // Rules 6 to 9 read "no sound" or "a side gone" and mean something only for a call known to have connected, and only over
        // a record that was not cut: a cut part is not measured, never silence.
        val judgeable = f.connection is Connection.Yes && !track.truncated
        val soundHeard = heard(track, fromWindow, toWindow)

        // 5: Microphone access blocked, and zeros at or after the reading.
        micOffVerdict(f, track, fromWindow, toWindow, soundHeard)?.let { return it }

        // 6: nothing but zeros and dither over the whole judged span.
        if (judgeable && spanMs >= MIN_JUDGED_MS && !soundHeard) return CallOutcome.Failed(f.noSoundReason)

        // 7: Q1, one side of a connected two-channel call gone for the whole span: your side (channel 0) is SIDE_LOST, the other
        // person's (channel 1) OTHER_SIDE_LOST. An app call keeps this rule for YOUR side only, excused by the call app's own mute;
        // its dead far side is rule 10's (ONE_SIDED), so nothing is said twice.
        val dead = if (judgeable && spanMs >= MIN_JUDGED_MS && soundHeard) deadChannel(track, fromWindow, toWindow) else null
        // Whose side it is comes from the near channel only when that is KNOWN (an app call's is 0 by construction; a carrier call's is
        // the OEM's choice and learned later). Unknown, it says only that one side is gone.
        val near = certainNear(f)
        if (dead != null && (f.voip == null || dead == near) && !excusedByMuteOrHold(f, fromWindow, toWindow)) {
            return CallOutcome.Failed(
                when {
                    near == null -> FailureReason.ONE_SIDE_LOST
                    dead == near -> FailureReason.SIDE_LOST
                    else -> FailureReason.OTHER_SIDE_LOST
                },
            )
        }

        // A post-refusal capture must stand on its own. Use the same time threshold, exact
        // channel evidence and mute/hold exceptions as the full call, with absolute window offsets.
        if (judgeable) for (segment in f.retryWindows) {
            val start = maxOf(fromWindow, segment.first)
            val end = minOf(toWindow, segment.last + 1)
            if (end <= start || (end - start - track.gapWindows(start, end)) * WINDOW < MIN_JUDGED_MS) continue
            if (deadChannel(track, start, end) != null && !excusedByMuteOrHold(f, start, end)) {
                return CallOutcome.Failed(FailureReason.ONE_SIDE_LOST)
            }
        }

        // 8: the capture's own reads kept failing.
        if (f.connection is Connection.Yes && spanMs > 0 && f.readFaultMs > 0 &&
            (f.readFaultMs >= PART_SILENT_MS || f.readFaultMs * 100 >= spanMs * PART_SILENT_SHARE_PERCENT)
        ) {
            return CallOutcome.Failed(FailureReason.PART_SILENT, detail = "read faults")
        }

        // 9: every channel went to exact zeros and never came back.
        if (judgeable && soundHeard) return tailVerdict(f, track, fromWindow, toWindow, spanMs)
        return null
    }

    private fun micOffVerdict(f: CallFacts, track: CaptureLevelTrack, fromWindow: Int, toWindow: Int, soundHeard: Boolean): CallOutcome? {
        if (f.micBlockedAtMs.isEmpty()) return null
        val minWindows = (MIC_ZERO_RUN_MS / WINDOW).toInt()
        // A BLOCKED reading holds only until the next ALLOWED one: a stretch of zeros after the toggle was seen back on is not its doing.
        val intervals = f.micBlockedAtMs.map { blocked ->
            // The stretch that TRIGGERED the allowed reading began MIC_ZERO_RUN_MS before it, so the interval ends there, not at the reading.
            blocked - SLACK_MS to (f.micAllowedAtMs.filter { it > blocked }.minOrNull()?.let { it - MIC_ZERO_RUN_MS } ?: Long.MAX_VALUE)
        }
        // The toggle only silences the NEAR side: with the near channel known, zeros on the far channel are never its doing.
        // ...but only when that is CERTAIN (the app-call layout is ours). A learned or heuristic map can be wrong, and narrowing a cause
        // verdict on it turns a wrong map into a missed failure: then any channel counts.
        val certain = certainNear(f)
        val channels = certain?.takeIf { it in 0 until track.channels }?.let { listOf(it) } ?: (0 until track.channels).toList()
        val zeroAfterReading = channels.any { channel ->
            track.zeroStretches(channel, fromWindow, toWindow).any { (from, to) ->
                to - from >= minWindows && intervals.any { (start, end) -> to.toLong() * WINDOW >= start && from.toLong() * WINDOW < end }
            }
        }
        if (!zeroAfterReading) return null
        if (!soundHeard) return CallOutcome.Failed(FailureReason.NO_SOUND_MIC_OFF)
        // Your side off for the whole call while the other person was heard: say your side, not "part of the call".
        // Your side is claimed only when the near channel is KNOWN and is the dead one: a dead far side plus a toggle is not "your side".
        // With a certain near channel it must be the dead one; without one, the toggle plus a whole-call dead channel is itself the evidence
        // that the channel is yours (the toggle silences only the microphone), so no map is needed.
        val dead = if (track.channels == 2) deadChannel(track, fromWindow, toWindow) else null
        val ownSideGone = dead != null && (certain == null || dead == certain)
        return CallOutcome.Failed(if (ownSideGone) FailureReason.OWN_SIDE_MIC_OFF else FailureReason.PART_SILENT_MIC_OFF)
    }

    /** The near channel when it is known for CERTAIN (the app-call path); a learned, override or unknown source is not certain. */
    private fun certainNear(f: CallFacts): Int? = f.nearChannel.takeIf { f.nearSource == CallFacts.NEAR_CERTAIN }

    /** The channel that is exact zero for the whole span while the other has sound, else null. */
    fun deadChannel(track: CaptureLevelTrack, fromWindow: Int, toWindow: Int): Int? {
        if (track.channels != 2) return null
        return (0..1).firstOrNull { dead ->
            track.allAre(dead, LevelClass.ZERO, fromWindow, toWindow) && track.has(1 - dead, LevelClass.SOUND, fromWindow, toWindow)
        }
    }

    /** Mute and hold spans together cover the judged span to within [SLACK_MS]: only then is a zero side the user's or the other side's. */
    private fun excusedByMuteOrHold(f: CallFacts, fromWindow: Int, toWindow: Int): Boolean {
        val from = fromWindow.toLong() * WINDOW
        val to = toWindow.toLong() * WINDOW
        return coverage(f.muteSpans + f.holdSpans, from, to) >= (to - from) - SLACK_MS
    }

    /** Length of the union of [spans] inside [from, to]. */
    private fun coverage(spans: List<Span>, from: Long, to: Long): Long {
        var covered = 0L
        var reach = from
        for (span in spans.map { Span(maxOf(it.fromMs, from), minOf(it.toMs, to)) }.filter { it.toMs > it.fromMs }.sortedBy { it.fromMs }) {
            val start = maxOf(span.fromMs, reach)
            if (span.toMs > start) {
                covered += span.toMs - start
                reach = span.toMs
            }
        }
        return covered
    }

    /** The all-channel zero tail of the judged span, in ms (0 when the call did not end in zeros on every channel). */
    private fun tailMs(track: CaptureLevelTrack, fromWindow: Int, toWindow: Int): Long =
        track.trailingAllZeroWindows(fromWindow, toWindow).toLong() * WINDOW

    private fun tailVerdict(f: CallFacts, track: CaptureLevelTrack, fromWindow: Int, toWindow: Int, spanMs: Long): CallOutcome? {
        val tail = tailMs(track, fromWindow, toWindow)
        if (tail < maxOf(PART_SILENT_MS, spanMs * PART_SILENT_SHARE_PERCENT / 100)) return null
        val end = toWindow.toLong() * WINDOW
        val tailStart = end - tail
        // The tail is every channel at exact zero. A hold covers it, or a mute covers it (the far side was zero too, since the tail
        // says so): the two together must cover the tail to within the slack, the same test a lost side gets.
        if (coverage(f.muteSpans + f.holdSpans, tailStart, end) >= tail - SLACK_MS) return null
        val slackedStart = tailStart - SLACK_MS
        return when {
            !f.zeroRunSupported -> CallOutcome.Unverified(UnverifiedReason.HOLD_UNKNOWN)
            f.holdUnknownSpans.any { it.toMs >= slackedStart } -> CallOutcome.Unverified(UnverifiedReason.HOLD_UNKNOWN)
            f.holdKnownNotHeldAtMs < 0 || f.holdKnownNotHeldAtMs < slackedStart -> CallOutcome.Unverified(UnverifiedReason.HOLD_UNKNOWN)
            else -> CallOutcome.Failed(FailureReason.PART_SILENT)
        }
    }

    private fun windowFrom(f: CallFacts): Int = ((f.judgedFromMs + WINDOW - 1) / WINDOW).toInt()

    /** Any non-zero run holding sound inside the range, on any channel. */
    private fun heard(track: CaptureLevelTrack, fromWindow: Int, toWindow: Int): Boolean =
        (0 until track.channels).any { track.has(it, LevelClass.SOUND, fromWindow, toWindow) }

    /**
     * One always-on line that says what the verdict was built from, so "why was my call flagged / not flagged" can be answered
     * from a report. No names and no numbers of the user's: only durations, states and counts, each through its own typed argument.
     */
    fun evidence(f: CallFacts, outcome: CallOutcome): SafeLine {
        val track = f.track
        val sides = when {
            track == null -> CallLines.SIDES_NOT_MEASURED
            track.channels < 2 -> CallLines.SIDES_MONO
            else -> CallLines.SIDES_MEASURED
        }
        val connection = when (val c = f.connection) {
            is Connection.Yes -> SafeLine.of(CallLines.CONNECTED_YES, Arg.ms(c.answerOffsetMs))
            Connection.No -> SafeLine.of(CallLines.CONNECTED_NO)
            Connection.Unknown -> SafeLine.of(CallLines.WORD_UNKNOWN)
        }
        val fromWindow = windowFrom(f)
        val toWindow = track?.windows ?: 0
        val dead = track?.let { deadChannel(it, fromWindow, toWindow) }
        val zeroFromFirst = track != null && dead != null && track.classAt(dead, 0) == LevelClass.ZERO
        val tail = track?.let { tailMs(it, fromWindow, toWindow) } ?: 0L
        val end = toWindow.toLong() * WINDOW
        val tailCovered = if (tail > 0) coverage(f.muteSpans + f.holdSpans, end - tail, end) else 0L
        val micAccess = if (f.micBlockedAtMs.isEmpty()) SafeLine.of(CallLines.MIC_ACCESS_NOT_OFF) else SafeLine.of(CallLines.MIC_ACCESS_OFF, Arg.ms(f.micBlockedAtMs.min()))
        return SafeLine.of(
            CallLines.VERDICT_EVIDENCE,
            Arg.line(describeLine(outcome)), Arg.code(f.path), Arg.code(f.finish), Arg.line(connection), Arg.code(OffsetSource.of(f.offsetSource)),
            f.nearChannel?.let { Arg.count(it) } ?: Arg.line(SafeLine.of(CallLines.WORD_UNKNOWN)), Arg.code(NearSource.of(f.nearSource)),
            Arg.ms(track?.millis ?: -1L), Arg.line(SafeLine.of(if (track?.truncated == true) CallLines.WORD_CUT else CallLines.WORD_EMPTY)),
            Arg.line(SafeLine.of(sides)),
            dead?.let { Arg.count(it) } ?: Arg.line(SafeLine.of(CallLines.WORD_NONE)), Arg.flag(zeroFromFirst), Arg.ms(tail), Arg.ms(tailCovered),
            Arg.count(f.muteSpans.size), Arg.count(f.holdSpans.size), Arg.count(f.holdUnknownSpans.size),
            Arg.line(micAccess), Arg.count(f.micReads), Arg.ms(f.readFaultMs), Arg.ms(f.droppedTailMs), Arg.flag(f.captureThreadDied),
            Arg.line(HelperDeath.verdictPart(f.helperDeath, f.helperDiedAtMs)),
            Arg.line(SafeLine.of(if (f.muteSpans.isNotEmpty()) CallLines.MIC_MUTED_NOTE else CallLines.WORD_EMPTY)),
        )
    }

    /** [describe] as a typed line: the reason names are ours, and the detail is one of the fixed words (else `<detail>`). */
    fun describeLine(outcome: CallOutcome): SafeLine = when (outcome) {
        CallOutcome.Verified -> SafeLine.of(CallLines.VERDICT_VERIFIED)
        is CallOutcome.Failed -> if (outcome.detail == null) SafeLine.of(CallLines.VERDICT_FAILED, Arg.code(outcome.reason))
        else SafeLine.of(
            CallLines.VERDICT_FAILED_DETAIL, Arg.code(outcome.reason),
            Arg.line(SafeLine.of(when (outcome.detail) {
                "tail dropped" -> CallLines.VERDICT_DETAIL_TAIL_DROPPED
                "read faults" -> CallLines.VERDICT_DETAIL_READ_FAULTS
                else -> CallLines.VERDICT_DETAIL_OTHER
            })),
        )
        CallOutcome.NotConnected -> SafeLine.of(CallLines.VERDICT_NOT_CONNECTED)
        is CallOutcome.Unverified -> SafeLine.of(CallLines.VERDICT_UNVERIFIED, Arg.code(outcome.reason))
    }

    /**
     * A file with no audio in it, from a call that never connected: the one file the finish step may delete without being asked
     * (BabApps #334). Never a connected call's file, and never one big enough to hold audio.
     */
    fun isDiscardableStub(f: CallFacts, outcome: CallOutcome): Boolean =
        outcome == CallOutcome.NotConnected && f.sizeBytes in 1 until MIN_PLAUSIBLE_BYTES

    fun describe(outcome: CallOutcome): String = when (outcome) {
        CallOutcome.Verified -> "VERIFIED"
        is CallOutcome.Failed -> "FAILED ${outcome.reason}" + (outcome.detail?.let { " ($it)" } ?: "")
        CallOutcome.NotConnected -> "NOT_CONNECTED"
        is CallOutcome.Unverified -> "UNVERIFIED ${outcome.reason}"
    }
}
