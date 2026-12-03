/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import android.os.ParcelFileDescriptor
import com.baba.callvault.server.TakeoverCode
import com.baba.callvault.server.TakeoverCtl
import com.baba.callvault.server.TakeoverReply

/** The step an UNKNOWN or a refusal came at (a closed word for the log). */
enum class TakeoverStep { PIPES, ASK, REPLY, RELAY }

/** How the continuation ended, for the caller that owns today's tail (design §3.2 step 8). */
sealed class TakeoverResult {
    /** Never asked: [code] says which eligibility row refused. Today's tail. */
    data class Skipped(val code: SkipCode) : TakeoverResult()

    /** The recorder refused (or the pipes could not be made). Today's tail. */
    data class Refused(val reply: TakeoverReply?, val step: TakeoverStep) : TakeoverResult()

    /** The answer was UNKNOWN (timeout, throw, garbage): the recorder was told to stop. Today's tail. */
    data class Unknown(val step: TakeoverStep) : TakeoverResult()

    /** No FIRST event within its bound, or none before the stream ended. The recorder was stopped. Today's tail. */
    data class FirstMissing(val late: Boolean) : TakeoverResult()

    /** The both-sides gate failed: the recorder was stopped and the relay cancelled. A loud end (design §3.5). */
    data class GateFailed(val fail: GateFail, val channel: Int, val gapMs: Long) : TakeoverResult()

    /** The stream ended without a stop (read error, app gone, recorder gone, bad control data). A loud early end; the file keeps what it has. */
    data class Ended(val end: RelayEnd, val resumed: Boolean, val streamedMs: Long) : TakeoverResult()

    /** A stop (the call ended) was handled: the recorder stopped and the relay finished or was cancelled. A normal end. */
    data class Stopped(val resumed: Boolean, val streamedMs: Long, val tailBounded: Boolean) : TakeoverResult()
}

/**
 * The drain thread's continuation after a SOURCE end (G02-D2, design §3.2): ask the recorder for a new capture, wait without polling for its
 * first frame, mark and write the first gap, hold the stream to the both-sides gate, then wait for the stop or the stream's end.
 * Everything it touches comes through [Ports], so every row of the failure walk is a test with fakes.
 */
class TakeoverSegment(
    private val ports: Ports,
    private val signal: TakeoverSignal,
    /** The bounds, from [TakeoverThresholds]; a test shortens them. */
    private val firstWaitMs: Long = TakeoverThresholds.FIRST_WAIT_MS,
    private val eofWaitMs: Long = TakeoverThresholds.EOF_WAIT_MS,
    private val gateBoundMs: Long = GATE_BOUND_MS,
) {

    interface Ports {
        /** Makes the two pipes; null when they could not be made (nothing is left open). */
        fun createPipes(): Pipes?

        /** `takeOverCapture` through a bounded call; null on a timeout, a throw or no answer (UNKNOWN). Never throws. */
        fun ask(pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor): String?

        /** `stopHandoff`, bounded (1 s); a timeout is logged and the read ends are closed anyway (the EPIPE backstop). */
        fun stopRecorder()

        /** The relay over the two read ends and the recording's sink, hooked to [signal] and the gate. */
        fun newRelay(pcmIn: ParcelFileDescriptor, ctlIn: ParcelFileDescriptor, shape: TakeoverReply, hooks: RelayHooks): TakeoverStreamRelay

        /** The encoder is told the first gap's length before its zeros are written. */
        fun markGapNext(frames: Long)

        /** A mid-stream gap of [frames] recording frames begins after [streamOutFrame] frames of the stream's output (the encoder marks it). */
        fun markGapAtStream(streamOutFrame: Long, frames: Long)

        /** The relay applied a GAP of [ms] ms of lost audio of this [kind]: for the always-on log. */
        fun streamGap(kind: TakeoverCtl.GapKind, ms: Long)

        /** The relay applied a restore or re-route hint (the gate re-arms): for the always-on log. */
        fun streamRestored()

        /** The first gap was measured: its length and which clock it came from (MEASURED, UNTRUSTED, NEGATIVE): for the always-on log and the OP9 calibration. */
        fun firstFrame(gap: FirstGap.Result)

        /** The gate said pass or fail, with what it measured on part 2 (shape, identical percent, counted ms): for the log and the calibration. */
        fun gateVerdict(verdict: GateVerdict, measured: CaptureShape, identicalPercent: Int, countedMs: Long)

        /**
         * The verdict of the FAR-only gate after a far-source change (G02-D3 §4.4): the far side after a swap. It is the route's to act on (a failed far
         * gate sends the call back to VOICE_CALL's far), never a segment end. Default: ignored by a world that has no route.
         */
        fun farGateVerdict(verdict: GateVerdict, countedMs: Long) {}

        /** The recording's clock: CLOCK_BOOTTIME now, and when the last part-1 audio ended on it. */
        fun boottimeNowNs(): Long
        fun audioEndBoottimeNs(): Long

        /** The recording's sample rate: the first gap's zero frames are written at it. */
        fun targetRate(): Int

        /** Registers the relay's cancel for [HandoffReceiver.stop]'s fallback (compare-and-clear by the caller); null clears it. */
        fun registerCancel(cancel: (() -> Unit)?)

        /** The tail of the call that could not be saved when the relay was cancelled at a stop (ms, an upper bound). */
        fun addTail(ms: Long)

        /**
         * How far the recorder's stream runs behind capture time (G02-D3): a COMPOSITE takeover's output is held back so a foreign player is seen before its audio could
         * leave. A recorder that DIES loses at most this much of the call's tail; it is counted and logged as a tail, never silent. 0 for a plain takeover.
         */
        fun compositeDelayMs(): Long = 0L

        /** A both-sides gate passed: "Recording resumed after a gap of N s". [shapeProven] is false when the shape could not be measured (PASS_SHAPE_UNPROVEN). */
        fun resumed(gapMs: Long, shapeProven: Boolean)

        fun log(event: String)
    }

    class Pipes(val pcmRead: ParcelFileDescriptor, val pcmWrite: ParcelFileDescriptor, val ctlRead: ParcelFileDescriptor, val ctlWrite: ParcelFileDescriptor)

    /** What the relay tells the segment; every call only sets a flag on the signal or tells a port (the drain thread acts). */
    inner class RelayHooks : TakeoverStreamRelay.Hooks {
        @Volatile var first: TakeoverCtl.Event.First? = null
        @Volatile var gate: GateVerdict = GateVerdict.Pending

        /** The FIRST failure the gate gave, kept as it was (never overwritten): a later re-arm can turn [gate] to Pass before the drain thread reads it. */
        @Volatile var firstFail: GateVerdict.Fail? = null
        @Volatile var end: RelayEnd? = null
        /** The gate is pending and the latest frames were muted or held (r4: mute and hold never end a recording). */
        @Volatile var gateOnMute: Boolean = false
        @Volatile var streamedMs: Long = 0L
        @Volatile var rate: Int = 0

        override fun onGateWait(mutedOrHeld: Boolean) { gateOnMute = mutedOrHeld }
        override fun onFirst(first: TakeoverCtl.Event.First) { this.first = first; rate = first.rate; signal.set(TakeoverSignal.FIRST) }
        override fun markGapAtStream(streamOutFrame: Long, frames: Long) = ports.markGapAtStream(streamOutFrame, frames)
        override fun onGate(verdict: GateVerdict, gate: BothSidesGate) {
            this.gate = verdict
            if (verdict is GateVerdict.Fail && firstFail == null) firstFail = verdict
            ports.gateVerdict(verdict, gate.measuredShape(), gate.identicalPercent(), gate.countedMs())
            signal.set(if (verdict is GateVerdict.Pass) TakeoverSignal.GATE_PASS else TakeoverSignal.GATE_FAIL)
        }
        override fun onFarGate(verdict: GateVerdict, gate: BothSidesGate) {
            // The far channel after a swap: told to the route, never a signal (a second verdict is not a segment end).
            ports.farGateVerdict(verdict, gate.countedMs())
        }
        override fun onStreamEvent(event: TakeoverCtl.Event, atOutFrame: Long) {
            when (event) {
                is TakeoverCtl.Event.Gap -> ports.streamGap(event.kind, if (rate > 0) event.frames * 1000L / rate else 0L)
                is TakeoverCtl.Event.Restored -> ports.streamRestored()
                else -> Unit
            }
        }
        override fun onEnd(end: RelayEnd, streamFrames: Long) {
            this.end = end; streamedMs = if (rate > 0) streamFrames * 1000L / rate else 0L
            signal.set(TakeoverSignal.RELAY_END)
        }
    }

    /** Runs the continuation. Eligibility was decided by the caller. */
    fun run(): TakeoverResult {
        val pipes = ports.createPipes() ?: return TakeoverResult.Refused(null, TakeoverStep.PIPES)
        val replyText = try {
            ports.ask(pipes.pcmWrite, pipes.ctlWrite)
        } finally {
            // The recorder holds its own copies; ours go now, whatever it answered, so a recorder that dies leaves EPIPE, not a hang.
            runCatching { pipes.pcmWrite.close() }
            runCatching { pipes.ctlWrite.close() }
        }
        val reply = TakeoverReply.parse(replyText)
        if (reply == null) {
            // UNKNOWN: the recorder may still be opening. Stop it, and close what we hold, so a late open meets the stop or EPIPE.
            ports.stopRecorder()
            closeReads(pipes)
            return TakeoverResult.Unknown(if (replyText == null) TakeoverStep.ASK else TakeoverStep.REPLY)
        }
        if (reply.code != TakeoverCode.TAKEN) {
            closeReads(pipes)
            return TakeoverResult.Refused(reply, TakeoverStep.ASK)
        }
        if (signal.has(TakeoverSignal.STOP)) { ports.stopRecorder(); closeReads(pipes); return TakeoverResult.Stopped(false, 0L, false) }

        val hooks = RelayHooks()
        val relay = try {
            ports.newRelay(pipes.pcmRead, pipes.ctlRead, reply, hooks)
        } catch (e: Exception) {
            // The recorder is already streaming into pipes nobody will read: stop it, and close what we hold.
            ports.stopRecorder(); closeReads(pipes)
            return TakeoverResult.Unknown(TakeoverStep.RELAY)
        }
        val cancel: () -> Unit = { relay.cancel() }
        ports.registerCancel(cancel)
        try {
            relay.start()
            return afterStart(relay, hooks)
        } finally {
            ports.registerCancel(null)
        }
    }

    private fun afterStart(relay: TakeoverStreamRelay, hooks: RelayHooks): TakeoverResult {
        // T4: the first control event.
        var w = signal.await(TakeoverSignal.STOP or TakeoverSignal.FIRST or TakeoverSignal.RELAY_END, firstWaitMs)
        if (w and TakeoverSignal.STOP != 0) return stopped(relay, hooks, resumed = false)
        val first = hooks.first
        if (first == null || w and TakeoverSignal.FIRST == 0) {
            ports.stopRecorder(); relay.cancel(); relay.awaitDone(eofWaitMs)
            return TakeoverResult.FirstMissing(late = w == 0)
        }

        // The first gap: from the end of part 1's audio to the first captured frame, on one clock (CLOCK_BOOTTIME).
        val gap = FirstGap.of(first.boottimeNs, first.measured, ports.audioEndBoottimeNs(), ports.boottimeNowNs())
        ports.firstFrame(gap)
        val gapFrames = gap.ms * ports.targetRate() / 1000L
        ports.markGapNext(gapFrames)
        relay.go(gapFrames)

        // T5a: the gate. Nothing is claimed until it passes.
        // A wait that is only mute or hold is never a wedge (r4, owner: mute and hold never end a recording): the bound is renewed while the gate has no
        // verdict and the latest frames were muted or held. A non-muted dead side still reaches the bound and ends with its own label, below.
        var slices = 0L
        do {
            w = signal.await(TakeoverSignal.STOP or TakeoverSignal.GATE_PASS or TakeoverSignal.GATE_FAIL or TakeoverSignal.RELAY_END, gateBoundMs)
            slices++
        } while (w == 0 && hooks.gateOnMute && slices * gateBoundMs.coerceAtLeast(1L) < CALL_CEILING_MS)
        when {
            w and TakeoverSignal.STOP != 0 -> return stopped(relay, hooks, resumed = false)
            w and TakeoverSignal.GATE_FAIL != 0 -> {
                val f = hooks.firstFail ?: GateVerdict.Fail(GateFail.SIDES_TIMEOUT_ZERO) // never a cast of the live verdict (it may be Pass again)
                ports.stopRecorder(); relay.cancel(); relay.awaitDone(eofWaitMs)
                return TakeoverResult.GateFailed(f.code, f.channel, gap.ms)
            }
            w and TakeoverSignal.GATE_PASS != 0 -> ports.resumed(gap.ms, (hooks.gate as? GateVerdict.Pass)?.shapeProven ?: false)
            w and TakeoverSignal.RELAY_END != 0 -> return ended(relay, hooks, resumed = false)
            else -> { // the gate bound itself passed without a verdict: the gate has its own cap, so this is a wedge, never a pass
                ports.stopRecorder(); relay.cancel(); relay.awaitDone(eofWaitMs)
                return TakeoverResult.GateFailed(GateFail.SIDES_TIMEOUT_ZERO, -1, gap.ms)
            }
        }

        // T5b: streaming, until the stop, the stream's end, or a later gate FAIL. The relay re-arms the gate at every GAP and restore (design
        // §3.5), so a part 2 that lost a side or its shape after the first pass is a loud early end here, never a quiet one-sided "resumed" (r2 H1).
        w = signal.await(TakeoverSignal.STOP or TakeoverSignal.RELAY_END or TakeoverSignal.GATE_FAIL, CALL_CEILING_MS)
        return when {
            w and TakeoverSignal.STOP != 0 -> stopped(relay, hooks, resumed = true)
            w and TakeoverSignal.RELAY_END != 0 -> ended(relay, hooks, resumed = true)
            else -> sidesLost(relay, hooks)
        }
    }

    /** A stop: the recorder is told (bounded), then the relay is read to EOF within a bound; past it the relay is cancelled and the tail counted. */
    private fun stopped(relay: TakeoverStreamRelay, hooks: RelayHooks, resumed: Boolean): TakeoverResult {
        ports.stopRecorder()
        val finished = relay.awaitDone(eofWaitMs)
        if (!finished) {
            relay.cancel()
            relay.awaitDone(eofWaitMs)
            ports.addTail(eofWaitMs)
        }
        return TakeoverResult.Stopped(resumed, hooks.streamedMs, tailBounded = !finished)
    }

    /** The gate failed after it had passed: the recorder is stopped, the relay cancelled, and the end is loud (the file keeps what it has). */
    private fun sidesLost(relay: TakeoverStreamRelay, hooks: RelayHooks): TakeoverResult {
        ports.stopRecorder(); relay.cancel(); relay.awaitDone(eofWaitMs)
        return TakeoverResult.Ended(RelayEnd.SIDES_LOST_AFTER_RESTORE, resumed = true, hooks.streamedMs)
    }

    private fun ended(relay: TakeoverStreamRelay, hooks: RelayHooks, resumed: Boolean): TakeoverResult {
        val end = hooks.end ?: RelayEnd.RECORDER_GONE
        // A recorder that died (no END, no stop) took the composite's held tail with it: at most its delay, said as a tail (bounded, logged), never dropped quietly.
        if (end == RelayEnd.RECORDER_GONE && !signal.has(TakeoverSignal.STOP)) ports.compositeDelayMs().takeIf { it > 0L }?.let { ports.addTail(it) }
        // The recorder may still hold the record (a sink error, bad control data): stopping is idempotent.
        if (end != RelayEnd.STOP) ports.stopRecorder()
        if (!relay.awaitDone(eofWaitMs)) { relay.cancel(); relay.awaitDone(eofWaitMs) }
        return if (end == RelayEnd.STOP && signal.has(TakeoverSignal.STOP)) TakeoverResult.Stopped(resumed, hooks.streamedMs, false)
        else TakeoverResult.Ended(end, resumed, hooks.streamedMs)
    }

    private fun closeReads(p: Pipes) {
        runCatching { p.pcmRead.close() }
        runCatching { p.ctlRead.close() }
    }

    companion object {
        /** The gate has its own wall cap ([TakeoverThresholds.GATE_CAP_MS]); the wait outlasts it by a margin so the gate's verdict, not this wait, ends it. */
        const val GATE_BOUND_MS = TakeoverThresholds.GATE_CAP_MS + 5_000L

        /** The longest a call can last; the wait for a stop never reaches it, and it keeps the wait finite. */
        const val CALL_CEILING_MS = 12L * 60L * 60L * 1000L
    }
}

/** The first gap (design §3.2 step 6): the time between part 1's last audio and the recorder's first frame, with the clamps and codes of r2. */
object FirstGap {
    enum class Clock { MEASURED, UNTRUSTED, NEGATIVE }

    class Result(val ms: Long, val clock: Clock)

    /**
     * [firstFrameNs] and [audioEndNs] are CLOCK_BOOTTIME, one clock across the two processes. In [0, GAP_MAX] and measured: that is the gap.
     * Below 0: zero, NEGATIVE. Above GAP_MAX or not measured: the app's own upper bound (now minus the end of part 1), UNTRUSTED.
     */
    fun of(firstFrameNs: Long, measured: Boolean, audioEndNs: Long, nowNs: Long): Result {
        val gapMs = (firstFrameNs - audioEndNs) / 1_000_000L
        val bound = ((nowNs - audioEndNs) / 1_000_000L).coerceIn(0L, TakeoverThresholds.GAP_MAX_MS)
        return when {
            measured && gapMs in 0..TakeoverThresholds.GAP_MAX_MS -> Result(gapMs, Clock.MEASURED)
            measured && gapMs < 0 -> Result(0L, Clock.NEGATIVE)
            else -> Result(bound, Clock.UNTRUSTED)
        }
    }
}
