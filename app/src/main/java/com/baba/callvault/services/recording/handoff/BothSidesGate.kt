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
enum class GateFail { SIDES_ZERO, SHAPE_CHANGED_TO_MIXED, SHAPE_CHANGED_TO_MONO, SIDES_TIMEOUT_ZERO }

/**
 * The both-sides gate (G02-D2, design §3.5, D-7): "resumed" may be claimed only when part 2 meets part 1's standard. It runs on the stream's
 * PCM before conversion, in 100 ms windows, and is pure (a fake clock drives it).
 *
 * - **Levels (every reference):** every channel needs at least one counted window with peak above 0, once [TakeoverThresholds.GATE_COUNTED_MS]
 *   of windows have counted; a channel still at exact zero then is `SIDES_ZERO(ch)`. A mono stream's one channel is held to this too.
 * - **Reference SEPARATED:** part 2 must measure SEPARATED over the counted sound. MIXED or a mono stream is a shape change (a fail);
 *   still UNKNOWN at the cap with both channels non-zero is PASS with the shape unproven (logged, never read as proven).
 * - **Reference MIXED, MONO or none:** the level rule only. A mixed or mono part 2 equals a mixed part 1, and a separated one is better.
 * - **Cap:** the wall time since the gate armed, NOT counting muted or held time, is bounded; a gate that never saw enough counted time then fails as
 *   SIDES_TIMEOUT_ZERO. Mute and hold never fail it (r4b): they leave it Pending, and a call that ends so is judged by the end-of-call verdict.
 * - **After PASS:** nothing ends the stream (R5-M4); a channel at exact zero for [TakeoverThresholds.GATE_COUNTED_MS] is reported once per
 *   run through [onStreamZero] and left to the end-of-call verdict, exactly as for part 1. The gate re-arms only at [rearm].
 * - **After a re-arm (r3, D-7: never stricter than part 1):** the call has already been claimed, and ending it loses everything after, so the bar is
 *   the one the first check has at its END, not at its start. A side at exact zero is waited out: it fails only when [TakeoverThresholds.GATE_CAP_MS]
 *   of COUNTED time (mute, hold and unreadable time excluded) have passed with that side still at zero, never earlier and never by the wall clock.
 *   Mute and hold never fail a re-armed gate at all. A restore may be a ROUTE change (built-in, Bluetooth, wired), whose shape differs from part 1's:
 *   before a shape fail is given, [reroute] is asked whether the route changed and, if so, for the new route's own reference (null = unchanged).
 * - **The first check asks too (r4):** a takeover opens after a route change just as often (a Bluetooth switch is #104's own trigger), so part 1's shape
 *   says nothing about part 2's route; [reroute] compares with part 1's route and gives the current route's reference.
 */
class BothSidesGate(
    private val channels: Int,
    private val sampleRate: Int,
    reference: CaptureShape,
    private val nowMs: () -> Long,
    private val onStreamZero: (channel: Int, ms: Long) -> Unit = { _, _ -> },
    /** Asked just before any shape fail: the new route's reference when the route changed since the last look, else null. */
    private val reroute: () -> CaptureShape? = { null },
    /** Called once, the first time a window's mute or hold state could not be read (r4c): the always-on log says so. */
    private val onUnreadable: () -> Unit = {},
) {
    private var reference: CaptureShape = reference
    private var rearmed = false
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
    private var unreadableMs = 0L
    private var unreadableSaid = false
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

    /** The state of the frames last accepted: the segment reads it at its bound to tell a muted or held wait from a dead one. */
    @Volatile private var lastState = CountState.COUNT

    /** True while the gate has no verdict and the latest frames were muted or held: such a wait is never a wedge and never ends a recording (r4). */
    fun waitingOnMuteOrHold(): Boolean = verdict == GateVerdict.Pending && (lastState == CountState.MUTED || lastState == CountState.HELD || lastState == CountState.UNREADABLE)

    /** A known capture change (a GAP or a restore): the gate judges the new capture from the start, by the re-armed rules (class KDoc). The reference stays unless [reroute] says the route changed. */
    fun rearm() {
        rearmed = true
        armedAtMs = nowMs(); countedMs = 0; mutedMs = 0; heldMs = 0; unreadableMs = 0
        nonZero.fill(false); shapeMeter.reset(); filled = 0; peaks.fill(0)
        windowState = CountState.COUNT; lastState = CountState.COUNT
        zeroRunMs.fill(0); zeroReported.fill(false)
        verdict = GateVerdict.Pending
    }

    /**
     * The far source of a composite changed (K2, G02-D3 §4.4): only the far channel is judged afresh, by the re-armed wait-to-cap rule. The near side did
     * not change, so what it proved stays. [carryHeard]: the far candidate had sound within the last 10 s, so the far side's level rule is met at once and the
     * gate only watches for a fail. Mute and hold neither count nor fail, as after any re-arm.
     */
    fun rearmFar(farChannel: Int, carryHeard: Boolean) {
        val keep = nonZero.copyOf()
        rearm()
        for (c in 0 until channels) nonZero[c] = if (c == farChannel) carryHeard else keep[c]
    }

    /** Adds whole frames of interleaved PCM-16 from the stream; [state] is what mute and hold said for these frames. */
    fun accept(pcm: ByteArray, length: Int, state: CountState) {
        val whole = (minOf(length, pcm.size) / frameBytes) * frameBytes
        lastState = state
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
            CountState.UNREADABLE -> {
                // r4c: an unreadable mute or hold state is treated like mute for ENDING (never ends the recording), but sound seen in it is still proof of that
                // side, so both sides with sound pass; a side at zero in it is NOT judged dead (it may be muted), it leaves the gate Pending.
                unreadableMs += ms; countedMs += ms
                for (c in 0 until channels) if (peaks[c] > 0) nonZero[c] = true
                if (!unreadableSaid) { unreadableSaid = true; runCatching { onUnreadable() } }
            }
        }
        if (verdict is GateVerdict.Pass || rearmed) trackStreamZero(ms)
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
        if (rearmed) evaluateRearmed() else evaluateFirst()
    }

    /** The first check: 2 s of counted sound, or the wall cap. */
    private fun evaluateFirst() {
        if (countedMs >= TakeoverThresholds.GATE_COUNTED_MS) {
            val zeroSide = (0 until channels).firstOrNull { !nonZero[it] }
            if (zeroSide == null) { shapeVerdict()?.let { verdict = it; return } }
            else if (unreadableMs == 0L) { verdict = GateVerdict.Fail(GateFail.SIDES_ZERO, zeroSide); return }
        }
        // The cap runs on time that was NOT muted or held (r4b: mute and hold never end a recording, as in part 1; D-7). A muted or held gate stays
        // Pending and the segment renews its bound; only a side that is dead while live ends here.
        if (nowMs() - armedAtMs - mutedMs - heldMs - unreadableMs >= TakeoverThresholds.GATE_CAP_MS) {
            verdict = if (countedMs >= TakeoverThresholds.GATE_COUNTED_MS) GateVerdict.Pass(shapeProven = false) // levels passed above; the shape never became knowable
            else GateVerdict.Fail(GateFail.SIDES_TIMEOUT_ZERO)
        }
    }

    /**
     * After a re-arm (r3): a side still at zero is waited out until the counted cap; mute and hold neither count nor fail. Both sides showing sound
     * with the shape unknowable by the cap is a pass with the shape unproven, as in the first check.
     */
    private fun evaluateRearmed() {
        val zeroSide = (0 until channels).firstOrNull { !nonZero[it] }
        if (zeroSide == null && countedMs >= TakeoverThresholds.GATE_COUNTED_MS) {
            shapeVerdict()?.let { verdict = it; return }
            if (countedMs >= TakeoverThresholds.GATE_CAP_MS) verdict = GateVerdict.Pass(shapeProven = false)
            return
        }
        if (zeroSide != null && unreadableMs == 0L && countedMs >= TakeoverThresholds.GATE_CAP_MS) verdict = GateVerdict.Fail(GateFail.SIDES_ZERO, zeroSide)
    }

    /** The shape rule for both sides non-zero: a verdict, or null when the shape is not yet knowable. Both checks ask [reroute] before a shape fail (r4). */
    private fun shapeVerdict(canReroute: Boolean = true): GateVerdict? {
        val shape = shapeMeter.shape()
        return when (reference) {
            CaptureShape.SEPARATED -> when {
                channels == 1 -> shapeFail(GateFail.SHAPE_CHANGED_TO_MONO, canReroute)
                shape == CaptureShape.SEPARATED -> GateVerdict.Pass(shapeProven = true)
                shape == CaptureShape.MIXED -> shapeFail(GateFail.SHAPE_CHANGED_TO_MIXED, canReroute)
                else -> null // UNKNOWN: more sound, or the cap
            }
            else -> GateVerdict.Pass(shapeProven = true)
        }
    }

    private fun shapeFail(code: GateFail, canReroute: Boolean): GateVerdict? {
        if (canReroute) {
            // Asked once per judgement, so a reroute that keeps answering cannot loop.
            val newReference = reroute()
            if (newReference != null) { reference = newReference; return shapeVerdict(canReroute = false) }
        }
        return GateVerdict.Fail(code)
    }
}
