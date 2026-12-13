/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The gate's up facts as its samples come in (BabApps #569 r7, design D3), fed only after the session's first IN_CALL: L ([lastUpMs]) is the
 * done time of the last UP sample, and it also advances on MAYBE samples until the first DOWN sample after the last UP; a DOWN sample freezes it
 * until the next UP. E ([downEvidence]) is over the samples after L. Watch thread only, like the gate that owns it.
 */
internal class UpTrack {
    var lastUpMs: Long? = null
        private set
    var inDown = false
        private set
    var downEvidence = ManagedSpan.TRUE
        private set
    var lastClass: SampleClass? = null
        private set
    private var firstInCallMs: Long? = null
    private var upCount = 0
    private var upEvidence = ManagedSpan.TRUE

    fun observe(cls: SampleClass, evidence: ManagedSpan, s: ModeSample) {
        if (firstInCallMs == null && s.mode == CallMode.IN_CALL) firstInCallMs = s.startedAtMs
        lastClass = cls
        when (cls) {
            SampleClass.UP -> {
                upEvidence = if (inDown) downEvidence else ManagedSpan.TRUE
                upCount++
                inDown = false
                downEvidence = ManagedSpan.TRUE
                lastUpMs = s.doneAtMs
            }
            SampleClass.MAYBE -> if (inDown) downEvidence = worse(downEvidence, evidence) else lastUpMs = s.doneAtMs
            SampleClass.DOWN -> { inDown = true; downEvidence = worse(downEvidence, evidence) }
        }
    }

    /** E of the down span a resume ends (TRUE when no down span is open). */
    fun evidenceAtResume(): ManagedSpan = if (inDown) downEvidence else ManagedSpan.TRUE

    fun facts(): UpFacts = UpFacts(lastUpMs, firstInCallMs, upCount, upEvidence)

    companion object {
        /** FALSE beats UNKNOWN beats TRUE. */
        fun worse(a: ManagedSpan, b: ManagedSpan): ManagedSpan = when {
            a == ManagedSpan.FALSE || b == ManagedSpan.FALSE -> ManagedSpan.FALSE
            a == ManagedSpan.UNKNOWN || b == ManagedSpan.UNKNOWN -> ManagedSpan.UNKNOWN
            else -> ManagedSpan.TRUE
        }
    }
}

/** How one missing span splits (design D3): [markedMs] is call time to mark now; [heldMs] lies after L and waits in the ledger. */
internal class SpanMark(val markedMs: Long, val heldMs: Long, val beforeFirstInCall: Boolean)

/**
 * The missing-span rule (design D3): a span `[a, b]` missing from the file is marked as GAP windows for `[max(a, first IN_CALL), min(b, L)]`; what
 * lies after L is held back; nothing before the session's first IN_CALL is marked (when the mode has not said IN_CALL yet, all of it is held as
 * pre-connect time). One function gives both the marker and the tally's numbers, so they cannot disagree.
 */
internal object MissingSpan {
    fun mark(a: Long, b: Long, up: UpFacts): SpanMark {
        if (b <= a) return SpanMark(0L, 0L, false)
        val l = up.lastUpMs ?: return SpanMark(0L, b - a, beforeFirstInCall = true)
        val from = maxOf(a, up.firstInCallMs ?: a)
        val marked = (minOf(b, l) - from).coerceAtLeast(0L)
        val held = (b - maxOf(l, a)).coerceAtLeast(0L)
        return SpanMark(marked, held, false)
    }

    /** Marked frames: [ms] at the capture's rate, less the composite's pad, never below 0. */
    fun frames(ms: Long, padFrames: Long = 0L): Long =
        (ms * DirectCaptureConfig.SAMPLE_RATE / 1000L - padFrames).coerceAtLeast(0L)
}

/**
 * The held-back ledger (design D3): missing time that lies after L when it is decided. The next UP sample settles it: E TRUE or UNKNOWN marks it
 * (the call was shown up again and nothing showed a new call), E FALSE drops it (a new call). Time held before the session's first IN_CALL is
 * dropped at that IN_CALL. At the session's end it is dropped, except when the mode never said IN_CALL: then all of it is marked. Reader only.
 */
internal class HeldBackLedger {
    private var heldMs = 0L
    private var beforeFirstMs = 0L
    private var upCountAtHold = 0

    var markedMs = 0L
        private set
    var droppedMs = 0L
        private set

    val isEmpty: Boolean get() = heldMs == 0L && beforeFirstMs == 0L

    fun hold(m: SpanMark, up: UpFacts) {
        if (m.heldMs <= 0L) return
        if (m.beforeFirstInCall) { beforeFirstMs += m.heldMs; return }
        if (heldMs == 0L) upCountAtHold = up.upCount
        heldMs += m.heldMs
    }

    /** What [up] settles now; returns the ms to mark at the current stream position (0 when nothing). */
    fun settle(up: UpFacts): Long {
        if (beforeFirstMs > 0L && up.firstInCallMs != null) { droppedMs += beforeFirstMs; beforeFirstMs = 0L }
        if (heldMs == 0L || (up.upCount <= upCountAtHold && !up.blind)) return 0L
        val ms = heldMs
        heldMs = 0L
        if (up.upEvidence == ManagedSpan.FALSE) { droppedMs += ms; return 0L }
        markedMs += ms
        return ms
    }

    /** The session ends: returns the ms to mark (all of it only when the mode never said IN_CALL). */
    fun end(up: UpFacts): Long {
        val all = heldMs + beforeFirstMs
        heldMs = 0L
        beforeFirstMs = 0L
        if (up.firstInCallMs == null) { markedMs += all; return all }
        droppedMs += all
        return 0L
    }

    /** The always-on line at the end, when anything was held back. */
    fun line(): String? = if (markedMs == 0L && droppedMs == 0L) null else "held-back marked=$markedMs dropped=$droppedMs"
}
