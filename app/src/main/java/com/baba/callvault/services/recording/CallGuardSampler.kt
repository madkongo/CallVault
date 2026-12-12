/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.LiveCaptureZeroRun
import com.baba.callvault.services.recording.verdict.Span

/**
 * Once a second during a carrier call: is the mic muted, and, only while the capture's exact-zero run is long, is the call on
 * hold (BabApps #416). A hold records exact zeros, which is not a lost capture; but asking the shell for the call state costs a
 * `dumpsys` fork, so it is NOT done on a normal call: the hold probe starts once the live zero run reaches [PROBE_FROM_MS],
 * repeats every [PROBE_EVERY_TICKS] ticks while the run lasts, and stops when sound returns. A recorder without the
 * zero-run getter ([LiveCaptureZeroRun.UNSUPPORTED]) is never probed and its call is never judged part silent.
 * An unreadable hold answer is "unknown", never "not held".
 *
 * Since BabApps #432 it keeps SPANS, not single stamps: where the mic was muted, where the call was held, where the hold state
 * could not be read, and when Microphone access read BLOCKED. The verdict subtracts the spans from what it judges. Microphone
 * access is read whenever any capture channel has been exact zero for [MIC_CHECK_FROM_MS] (once per run), so a toggle switched
 * off mid-call is not missed. The older stamps stay, derived from the same reads, for the callers that read them.
 */
class CallGuardSampler(
    private val readZeroRunMs: () -> Long,
    private val isMuted: () -> Boolean,
    private val readHold: () -> Boolean?,
    private val nowMs: () -> Long,
    /** The run of windows in which ANY channel is exact zero; [LiveCaptureZeroRun.NONE] when there is none or it cannot be read. */
    private val readAnyZeroRunMs: () -> Long = { LiveCaptureZeroRun.NONE },
    /** True when Microphone access reads BLOCKED now, false when allowed, null when it could not be read. Blocking. */
    private val readMicBlocked: () -> Boolean? = { null },
) {

    /** What has been seen so far, as one immutable object (times are elapsed-realtime ms; -1 = never). */
    data class Seen(
        val mutedOrHeldAtMs: Long = -1L,
        val holdUnknownAtMs: Long = -1L,
        val holdKnownNotHeldAtMs: Long = -1L,
        val zeroRunUnsupported: Boolean = false,
        /** Stretches where the microphone was muted: from the first second seen muted to the last (elapsed-realtime ms). */
        val muteSpans: List<Span> = emptyList(),
        /** Stretches where the call was held, back to where the zeros began. */
        val holdSpans: List<Span> = emptyList(),
        /** Moments where the hold state could not be read. */
        val holdUnknownSpans: List<Span> = emptyList(),
        /** When each Microphone-access reading in the call said BLOCKED. */
        val micBlockedAtMs: List<Long> = emptyList(),
        /** When each Microphone-access reading said ALLOWED (elapsed-realtime ms). */
        val micAllowedAtMs: List<Long> = emptyList(),
        /** When the last reading that came back was taken (-1 never). */
        val lastMicReadAtMs: Long = -1L,
        /** The failed-read cap was reached: reads slow to one per [FAILED_READ_BACKOFF_MS] for the rest of the call. */
        val micReadsGaveUp: Boolean = false,
        /** How many Microphone-access readings were taken in the call (a failed or busy read is not counted). */
        val micReads: Int = 0,
    )

    private var tick = 0
    private var lastProbeTick = NEVER
    private var micBlockedThisRun = false
    private var newRunPending = false
    private var triggeredReads = 0
    private var failedReads = 0
    private var prevAnyZeroMs = LiveCaptureZeroRun.NONE
    private var lastMicAttemptAtMs = Long.MIN_VALUE
    var seen = Seen()
        private set

    /** Counts of hold reads, for the log and the tests. */
    var holdReads = 0
        private set

    /** Adds a BLOCKED Microphone-access reading taken by the service (at the call start, six seconds in) at [atMs]. */
    fun noteMicBlocked(atMs: Long) {
        seen = seen.copy(micBlockedAtMs = (seen.micBlockedAtMs + atMs).takeLast(MAX_KEPT), micReads = seen.micReads + 1, lastMicReadAtMs = atMs)
    }

    /** Counts a reading the service took that did not say BLOCKED (allowed), so the verdict line says how many were taken. */
    fun noteMicAllowed(atMs: Long) {
        seen = seen.copy(micAllowedAtMs = (seen.micAllowedAtMs + atMs).takeLast(MAX_KEPT), micReads = seen.micReads + 1, lastMicReadAtMs = atMs)
    }

    /** One second's sampling; returns what has been seen. */
    fun tick(): Seen {
        var s = seen
        val at = nowMs()
        if (runCatching { isMuted() }.getOrDefault(false)) {
            s = s.copy(mutedOrHeldAtMs = at, muteSpans = extend(s.muteSpans, at, from = at, joinWithin = MUTE_JOIN_MS))
        }
        val zero = runCatching { readZeroRunMs() }.getOrDefault(LiveCaptureZeroRun.NONE)
        if (zero == LiveCaptureZeroRun.UNSUPPORTED) {
            s = s.copy(zeroRunUnsupported = true)
        } else if (zero >= PROBE_FROM_MS) {
            if (lastProbeTick == NEVER || tick - lastProbeTick >= PROBE_EVERY_TICKS) {
                lastProbeTick = tick
                holdReads++
                val readAt = nowMs()
                s = when (runCatching { readHold() }.getOrNull()) {
                    true -> s.copy(
                        mutedOrHeldAtMs = readAt,
                        holdSpans = extend(s.holdSpans, readAt, from = readAt - zero, joinWithin = PROBE_EVERY_TICKS * 1_000L + 1_000L),
                    )
                    false -> s.copy(holdKnownNotHeldAtMs = readAt)
                    null -> s.copy(
                        holdUnknownAtMs = readAt,
                        holdUnknownSpans = (s.holdUnknownSpans + Span(readAt, readAt)).takeLast(MAX_KEPT),
                    )
                }
            }
        } else {
            lastProbeTick = NEVER // the run ended: a new one probes at once
        }
        s = checkMic(s)
        tick++
        seen = s
        return s
    }

    /**
     * Reads Microphone access while any channel has been exact zero for [MIC_CHECK_FROM_MS]. At most once per [MIC_READ_EVERY_MS]
     * per call, EXCEPT the first read of a NEW zero run (one that began, or restarted, since the last attempt), which is exempt but
     * still counts toward the limit afterwards: a toggle switched off mid-call is a new zero run and is read at once, even if a
     * far-side blip used the allowance a moment earlier. A reading that said BLOCKED ends the asking for that run; one that said
     * allowed is asked again after the limit; a failed or busy read is not counted as read and is retried at the next eligible moment.
     */
    private fun checkMic(s: Seen): Seen {
        if (triggeredReads >= MAX_TRIGGERED_READS) return s
        val anyZero = runCatching { readAnyZeroRunMs() }.getOrDefault(LiveCaptureZeroRun.NONE)
        // A run begins when it goes from nothing to something, and restarts when it gets shorter.
        if (anyZero > 0L && (prevAnyZeroMs <= 0L || anyZero < prevAnyZeroMs)) {
            newRunPending = true
            micBlockedThisRun = false
        }
        prevAnyZeroMs = anyZero
        if (anyZero < MIC_CHECK_FROM_MS || micBlockedThisRun) return s
        val now = nowMs()
        val sinceLast = if (lastMicAttemptAtMs == Long.MIN_VALUE) Long.MAX_VALUE else now - lastMicAttemptAtMs
        // A new run is exempt from the 30 s limit only if the last attempt is more than 10 s old: a far side that pauses (DTX) every few
        // seconds must not cost a dumpsys per pause.
        val exempt = newRunPending && sinceLast > NEW_RUN_MIN_SPACING_MS
        // A new run that comes too soon after the last attempt is refused its exemption for good, not held back until it ages in.
        if (newRunPending && !exempt) newRunPending = false
        // After the failed-read cap the reads slow to a long back-off (no exemption): a wedged shell is retried, not abandoned for the call.
        val backingOff = failedReads >= MAX_FAILED_READS
        if (backingOff && sinceLast < FAILED_READ_BACKOFF_MS) return s
        if (!backingOff && sinceLast < MIC_READ_EVERY_MS && !exempt) return s
        lastMicAttemptAtMs = now
        newRunPending = false
        val blocked = runCatching { readMicBlocked() }.getOrNull() ?: run {
            // Failed, busy or unreadable: not counted toward the cap of good reads, but a wedged shell must not hold the tick for ever.
            failedReads++
            return if (failedReads >= MAX_FAILED_READS) s.copy(micReadsGaveUp = true) else s
        }
        failedReads = 0 // a good read lifts the back-off
        triggeredReads++
        val counted = s.copy(micReads = s.micReads + 1, lastMicReadAtMs = now)
        if (!blocked) return counted.copy(micAllowedAtMs = (counted.micAllowedAtMs + now).takeLast(MAX_KEPT))
        micBlockedThisRun = true
        return counted.copy(micBlockedAtMs = (counted.micBlockedAtMs + now).takeLast(MAX_KEPT))
    }

    /** [spans] with the one that reaches [at] extended, or a new one from [from] when the last ended more than [joinWithin] ago. */
    private fun extend(spans: List<Span>, at: Long, from: Long, joinWithin: Long): List<Span> {
        val last = spans.lastOrNull()
        return if (last != null && at - last.toMs <= joinWithin) {
            spans.dropLast(1) + last.copy(toMs = at)
        } else {
            (spans + Span(from, at)).takeLast(MAX_KEPT)
        }
    }

    companion object {
        /** The zero run must be this long before the shell is asked anything. */
        const val PROBE_FROM_MS = 5_000L
        const val PROBE_EVERY_TICKS = 4

        /** A channel at exact zeros for this long is the moment to ask whether Microphone access is off. */
        const val MIC_CHECK_FROM_MS = 2_000L

        /** At most one triggered Microphone-access read per this long in a call (each forks a dumpsys). */
        const val MIC_READ_EVERY_MS = 30_000L
        /** At most this many sampler-triggered reads per call, whatever the zero runs do. */
        const val MAX_TRIGGERED_READS = 6

        /** At most this many FAILED (busy, unreadable) sampler reads per call. */
        const val MAX_FAILED_READS = 6

        /** Once [MAX_FAILED_READS] reads have failed, the next attempt waits this long (and again after each failure). */
        const val FAILED_READ_BACKOFF_MS = 300_000L

        /** A new zero run is exempt from the 30 s limit only if the last attempt is older than this. */
        const val NEW_RUN_MIN_SPACING_MS = 10_000L

        /** A mute seen again within this is the same mute (samples are a second apart). */
        private const val MUTE_JOIN_MS = 1_500L
        private const val MAX_KEPT = 64
        private const val NEVER = -1
    }
}
