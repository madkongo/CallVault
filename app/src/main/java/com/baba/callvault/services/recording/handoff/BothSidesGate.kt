/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

/** Whether the window now being filled may count toward the gate (design §3.5b: mute and hold are read on change, never per window). */
enum class CountState { COUNT, MUTED, HELD, UNREADABLE }

/** What the both-sides gate says. */
sealed class GateVerdict {
    object Pending : GateVerdict()
    data class Pass(val shapeProven: Boolean) : GateVerdict()
    data class Fail(val code: GateFail, val channel: Int = -1) : GateVerdict()
}

/** Why the gate failed (`CONT_ENDED(SIDES_*)`). */
enum class GateFail { SIDES_ZERO, SHAPE_CHANGED_TO_MIXED, SHAPE_CHANGED_TO_MONO, SIDES_TIMEOUT_MUTED, SIDES_TIMEOUT_HELD, SIDES_TIMEOUT_ZERO }

/**
 * The both-sides gate (G02-D2, design §3.5, D-7): "resumed" may be claimed only when part 2 meets part 1's standard. It runs on the stream's
 * PCM before conversion, in 100 ms windows, and is pure (a fake clock drives it).
 *
 * - **Levels (every reference):** every channel needs at least one counted window with peak above 0, once [TakeoverThresholds.GATE_COUNTED_MS]
 *   of windows have counted; a channel still at exact zero then is `SIDES_ZERO(ch)`. A mono stream's one channel is held to this too.
 * - **Reference SEPARATED:** part 2 must measure SEPARATED over the counted sound. MIXED or a mono stream is a shape change (a fail);
 *   still UNKNOWN at the cap with both channels non-zero is PASS with the shape unproven (logged, never read as proven).
 * - **Reference MIXED, MONO or none:** the level rule only. A mixed or mono part 2 equals a mixed part 1, and a separated one is better.
 * - **Cap:** the wall time since the gate (re)armed is bounded; a gate that never saw enough counted time fails as SIDES_TIMEOUT with the
 *   dominant reason (muted, held, or nothing but zeros). It is never read as "fine".
 * - **After PASS:** nothing ends the stream (R5-M4); a channel at exact zero for [TakeoverThresholds.GATE_COUNTED_MS] is reported once per
 *   run through [onStreamZero] and left to the end-of-call verdict, exactly as for part 1. The gate re-arms only at [rearm].
 */
class BothSidesGate(
    private val channels: Int,
    private val sampleRate: Int,
    private val reference: CaptureShape,
    private val nowMs: () -> Long,
    private val onStreamZero: (channel: Int, ms: Long) -> Unit = { _, _ -> },
) {
    private val windowFrames = maxOf(1, sampleRate * TakeoverThresholds.WINDOW_MS / 1000)
    private val frameBytes = 2 * channels
    private val shapeMeter = CaptureShapeMeter(channels, sampleRate)
    private val peaks = IntArray(2)
    private var filled = 0
    private var windowState = CountState.COUNT
    private var armedAtMs = nowMs()
    private var countedMs = 0L
    private var mutedMs = 0L
    private var heldMs = 0L
    private val nonZero = BooleanArray(2)
    private var verdict: GateVerdict = GateVerdict.Pending
    private val zeroRunMs = LongArray(2)
    private val zeroReported = BooleanArray(2)

    /** The gate's verdict so far. Pending until it can say pass or fail. */
    fun verdict(): GateVerdict = verdict

    /** The shape part 2 measured so far, for the log. */
    fun measuredShape(): CaptureShape = shapeMeter.shape()
    fun identicalPercent(): Int = shapeMeter.identicalPercent
    fun countedMs(): Long = countedMs

    /** A known capture change (a GAP or a restore): the gate judges the new capture from the start. The reference stays. */
    fun rearm() {
        armedAtMs = nowMs(); countedMs = 0; mutedMs = 0; heldMs = 0
        nonZero.fill(false); shapeMeter.reset(); filled = 0; peaks.fill(0)
        windowState = CountState.COUNT
        zeroRunMs.fill(0); zeroReported.fill(false)
        verdict = GateVerdict.Pending
    }

    /** Adds whole frames of interleaved PCM-16 from the stream; [state] is what mute and hold said for these frames. */
    fun accept(pcm: ByteArray, length: Int, state: CountState) {
        val whole = (minOf(length, pcm.size) / frameBytes) * frameBytes
        if (state != CountState.COUNT) windowState = if (windowState == CountState.COUNT) state else windowState
        shapeMeter.accept(pcm, whole, state == CountState.COUNT)
        var i = 0
        while (i < whole) {
            for (c in 0 until channels) {
                val s = ((pcm[i + 2 * c].toInt() and 0xFF) or (pcm[i + 2 * c + 1].toInt() shl 8)).toShort().toInt()
                val a = if (s < 0) -s else s
                if (a > peaks[c]) peaks[c] = a
            }
            if (++filled >= windowFrames) closeWindow()
            i += frameBytes
        }
        if (verdict == GateVerdict.Pending) evaluate()
    }

    private fun closeWindow() {
        val ms = TakeoverThresholds.WINDOW_MS.toLong()
        when (windowState) {
            CountState.COUNT -> {
                countedMs += ms
                for (c in 0 until channels) if (peaks[c] > 0) nonZero[c] = true
            }
            CountState.MUTED -> mutedMs += ms
            CountState.HELD -> heldMs += ms
            CountState.UNREADABLE -> {}
        }
        if (verdict is GateVerdict.Pass) trackStreamZero(ms)
        filled = 0; peaks.fill(0); windowState = CountState.COUNT
    }

    private fun trackStreamZero(ms: Long) {
        if (windowState != CountState.COUNT) return
        for (c in 0 until channels) {
            if (peaks[c] == 0) {
                zeroRunMs[c] += ms
                if (!zeroReported[c] && zeroRunMs[c] >= TakeoverThresholds.GATE_COUNTED_MS) { zeroReported[c] = true; onStreamZero(c, zeroRunMs[c]) }
            } else { zeroRunMs[c] = 0; zeroReported[c] = false }
        }
    }

    private fun evaluate() {
        val shape = shapeMeter.shape()
        if (countedMs >= TakeoverThresholds.GATE_COUNTED_MS) {
            for (c in 0 until channels) if (!nonZero[c]) { verdict = GateVerdict.Fail(GateFail.SIDES_ZERO, c); return }
            when (reference) {
                CaptureShape.SEPARATED -> when {
                    channels == 1 -> { verdict = GateVerdict.Fail(GateFail.SHAPE_CHANGED_TO_MONO); return }
                    shape == CaptureShape.SEPARATED -> { verdict = GateVerdict.Pass(shapeProven = true); return }
                    shape == CaptureShape.MIXED -> { verdict = GateVerdict.Fail(GateFail.SHAPE_CHANGED_TO_MIXED); return }
                    else -> {} // UNKNOWN: more sound, or the cap
                }
                else -> { verdict = GateVerdict.Pass(shapeProven = true); return }
            }
        }
        if (nowMs() - armedAtMs >= TakeoverThresholds.GATE_CAP_MS) {
            verdict = when {
                countedMs >= TakeoverThresholds.GATE_COUNTED_MS -> GateVerdict.Pass(shapeProven = false) // levels passed above; the shape never became knowable
                heldMs > 0 && heldMs >= mutedMs -> GateVerdict.Fail(GateFail.SIDES_TIMEOUT_HELD)
                mutedMs > 0 -> GateVerdict.Fail(GateFail.SIDES_TIMEOUT_MUTED)
                else -> GateVerdict.Fail(GateFail.SIDES_TIMEOUT_ZERO)
            }
        }
    }
}
