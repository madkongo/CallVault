/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.TakeoverCtl
import com.baba.callvault.utils.AppLogger
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** How the relay ended (design §3.2 step 8). */
enum class RelayEnd {
    STOP, READ_ERROR, APP_GONE, RECORDER_GONE, CTL_INVALID, SINK_BROKEN, CANCELLED, GO_LATE,

    /** The both-sides gate failed after a restore or a lost-audio re-arm: part 2 had passed and then lost a side or its shape (design §3.5). */
    SIDES_LOST_AFTER_RESTORE,
}

/**
 * Carries the recorder's takeover stream into the recording (G02-D2, design W5-G02-D2 r3.1 §3.2 step 7, §3.4). Runs on `cv-takeover-relay`.
 *
 * The PCM pipe holds raw PCM only (no header ever reaches the recording, M3). A second pipe carries fixed 24-byte control records, written
 * before the PCM they refer to. The relay:
 *  1. reads the control pipe until FIRST (a blocking read; a bounded wait is the drain thread's, which closes the pipe on expiry);
 *  2. tells the drain thread ([Hooks.onFirst]) and waits for [go], which carries the first gap's length: it writes that many zero frames, in
 *     the recording's shape, before any PCM (the drain thread has already asked the encoder to mark them);
 *  3. then, per chunk: reads PCM, drains the control pipe WITHOUT blocking (`available()`, partial records kept, L1), applies each event at
 *     its exact stream frame (a GAP writes zeros and marks the encoder at that output frame; a restore re-arms the gate), runs the gate on
 *     the stream's own PCM before conversion, converts to the recording's channels and rate, and writes through [sink].
 *
 * It never decides to end the call: the gate's verdict goes to the drain thread through [Hooks.onGate]. [cancel] closes both inputs, which
 * unblocks a read that is waiting.
 */
class TakeoverStreamRelay(
    private val pcmIn: InputStream,
    private val ctlIn: InputStream,
    private val sink: OutputStream,
    private val targetChannels: Int,
    private val targetRate: Int,
    private val makeGate: (streamChannels: Int, streamRate: Int) -> BothSidesGate,
    private val countState: () -> CountState,
    private val hooks: Hooks,
) {
    interface Hooks {
        fun onFirst(first: TakeoverCtl.Event.First)
        /** A mid-stream gap of [frames] recording frames begins after [streamOutFrame] frames of the stream's output. */
        fun markGapAtStream(streamOutFrame: Long, frames: Long)
        fun onGate(verdict: GateVerdict, gate: BothSidesGate)

        /**
         * The verdict of the gate after a far-source change ([TakeoverCtl.Event.Swapped]) that came once the first check had passed (G02-D3 §4.4, round 2's
         * risk): it judges the FAR channel only, so it is the route's to act on and never a reason to end the stream. Default: ignored.
         */
        fun onFarGate(verdict: GateVerdict, gate: BothSidesGate) {}
        fun onStreamEvent(event: TakeoverCtl.Event, atOutFrame: Long)
        fun onEnd(end: RelayEnd, streamFrames: Long)
        /** The gate has no verdict and is being muted or held (changes only). Default: ignored. */
        fun onGateWait(mutedOrHeld: Boolean) {}
    }

    private val go = CountDownLatch(1)
    @Volatile private var goFrames = 0L
    @Volatile private var cancelled = false
    private val done = CountDownLatch(1)

    /** The drain thread's go-ahead; [firstGapFrames] zero frames (in the recording's shape) are written before any PCM. */
    fun go(firstGapFrames: Long) { goFrames = firstGapFrames.coerceAtLeast(0L); go.countDown() }

    fun start() {
        Thread({ run() }, "cv-takeover-relay").apply { isDaemon = true }.start()
    }

    fun awaitDone(timeoutMs: Long): Boolean = done.await(timeoutMs, TimeUnit.MILLISECONDS)

    /** Gives up: both inputs are closed, which unblocks a read that is waiting, and a sink write that is waiting is told to stop. */
    fun cancel() {
        cancelled = true
        go.countDown()
        (sink as? PcmChannelRelay.Cancellable)?.cancel()
        runCatching { pcmIn.close() }
        runCatching { ctlIn.close() }
    }

    /** The whole relay on the calling thread (the thread body, and the tests'). Returns how it ended. */
    internal fun run(): RelayEnd {
        var end = RelayEnd.RECORDER_GONE
        var streamFrames = 0L
        try {
            val decoder = TakeoverCtl.Decoder()
            val pending = ArrayDeque<TakeoverCtl.Event>()
            val first = readFirst(decoder, pending) ?: return finish(if (cancelled) RelayEnd.CANCELLED else if (decoder.invalid) RelayEnd.CTL_INVALID else RelayEnd.RECORDER_GONE, 0L).also { end = it }
            hooks.onFirst(first)
            if (!go.await(GO_WAIT_MS, TimeUnit.MILLISECONDS) || cancelled) return finish(if (cancelled) RelayEnd.CANCELLED else RelayEnd.GO_LATE, 0L).also { end = it }
            val gate = makeGate(first.channels, first.rate)
            val out = Out(first.channels, first.rate)
            out.writeZeroFrames(goFrames) // the first gap, already marked on the encoder
            out.streamOutFrames = 0L // the stream's own output count starts after it

            val buf = ByteArray(CHUNK_BYTES)
            val frameBytes = 2 * first.channels
            var held = 0
            var lastVerdict: GateVerdict = GateVerdict.Pending
            // After a Swapped the gate judges the far channel alone (a far-only re-arm). Only once the first check has PASSED: until then the segment is
            // waiting for that verdict and must get it, whatever swapped meanwhile. A gap or a restore re-arms everything again and is the segment's.
            var firstPassed = false
            var farOnly = false
            var lastWait = false
            val ctlBuf = ByteArray(TakeoverCtl.RECORD_BYTES * 16)
            var ctlEof = false
            var endEvent: TakeoverCtl.Event.End? = null

            fun drainControl(): Boolean {
                while (!ctlEof && !decoder.invalid) {
                    val n = ctlIn.available()
                    if (n <= 0) break
                    val r = ctlIn.read(ctlBuf, 0, minOf(n, ctlBuf.size))
                    if (r < 0) { ctlEof = true; break }
                    pending.addAll(decoder.feed(ctlBuf, r))
                }
                return !decoder.invalid
            }

            fun applyUpTo(streamFrame: Long): Boolean {
                while (pending.isNotEmpty() && pending.first().streamFrame <= streamFrame) {
                    when (val e = pending.removeFirst()) {
                        is TakeoverCtl.Event.Gap -> {
                            val frames = e.frames * targetRate / first.rate
                            hooks.markGapAtStream(out.streamOutFrames, frames)
                            out.writeZeroFrames(frames)
                            hooks.onStreamEvent(e, out.streamOutFrames)
                            gate.rearm(); lastVerdict = GateVerdict.Pending; farOnly = false
                        }
                        is TakeoverCtl.Event.Swapped -> {
                            // A far-source change: the zeros of its gap are written and marked at the exact frame (the relay owns zeros and marks, r4-M3); the gate then
                            // judges the FAR channel afresh and keeps what the near side proved.
                            val frames = e.gapFrames * targetRate / first.rate
                            if (frames > 0L) { hooks.markGapAtStream(out.streamOutFrames, frames); out.writeZeroFrames(frames) }
                            hooks.onStreamEvent(e, out.streamOutFrames)
                            gate.rearmFar(e.farChannel, e.carryHeard); lastVerdict = GateVerdict.Pending; farOnly = firstPassed
                        }
                        is TakeoverCtl.Event.Restored -> { hooks.onStreamEvent(e, out.streamOutFrames); gate.rearm(); lastVerdict = GateVerdict.Pending; farOnly = false }
                        is TakeoverCtl.Event.End -> endEvent = e
                        is TakeoverCtl.Event.First -> return false // a second FIRST is not a thing
                    }
                }
                return true
            }

            while (true) {
                val n = pcmIn.read(buf, held, buf.size - held)
                if (n < 0) break
                // The events written before this PCM are readable now (they are written first).
                if (!drainControl() || !applyUpTo(streamFrames)) return finish(RelayEnd.CTL_INVALID, streamFrames).also { end = it }
                val total = held + n
                val whole = total - total % frameBytes
                if (whole > 0) {
                    // Events inside this chunk split it at their exact frame; each piece is gated, converted and written in order.
                    var off = 0
                    while (off < whole) {
                        val nextEvent = pending.firstOrNull()?.streamFrame
                        val pieceFrames = if (nextEvent != null && nextEvent > streamFrames) minOf((nextEvent - streamFrames).toInt(), (whole - off) / frameBytes) else (whole - off) / frameBytes
                        if (pieceFrames > 0) {
                            val bytes = pieceFrames * frameBytes
                            val piece = if (off == 0 && bytes == whole) buf else buf.copyOfRange(off, off + bytes)
                            gate.accept(piece, bytes, countState())
                            out.write(piece, bytes)
                            streamFrames += pieceFrames; off += bytes
                        }
                        if (!applyUpTo(streamFrames)) return finish(RelayEnd.CTL_INVALID, streamFrames).also { end = it }
                    }
                    val wait = gate.waitingOnMuteOrHold()
                    if (wait != lastWait) { lastWait = wait; hooks.onGateWait(wait) }
                    val v = gate.verdict()
                    if (v != lastVerdict && v !is GateVerdict.Pending) {
                        lastVerdict = v
                        if (farOnly) hooks.onFarGate(v, gate) else { if (v is GateVerdict.Pass) firstPassed = true; hooks.onGate(v, gate) }
                    }
                }
                held = total - whole
                if (held > 0) System.arraycopy(buf, whole, buf, 0, held)
            }
            // PCM is at EOF: whatever is left of the control pipe (END) is read to its end.
            while (!ctlEof && !decoder.invalid) {
                val r = ctlIn.read(ctlBuf, 0, ctlBuf.size)
                if (r < 0) break
                pending.addAll(decoder.feed(ctlBuf, r))
            }
            if (decoder.invalid || decoder.pendingBytes != 0) return finish(RelayEnd.CTL_INVALID, streamFrames).also { end = it }
            if (!applyUpTo(Long.MAX_VALUE)) return finish(RelayEnd.CTL_INVALID, streamFrames).also { end = it }
            end = when (endEvent?.reason) {
                TakeoverCtl.EndReason.STOP -> RelayEnd.STOP
                TakeoverCtl.EndReason.READ_ERROR -> RelayEnd.READ_ERROR
                TakeoverCtl.EndReason.APP_GONE -> RelayEnd.APP_GONE
                null -> if (cancelled) RelayEnd.CANCELLED else RelayEnd.RECORDER_GONE
            }
            return finish(end, streamFrames)
        } catch (e: IOException) {
            end = if (cancelled) RelayEnd.CANCELLED else RelayEnd.SINK_BROKEN
            AppLogger.w(TAG, "takeover relay ended: ${e.javaClass.simpleName}")
            return finish(end, streamFrames)
        } catch (e: RuntimeException) {
            AppLogger.e(TAG, "takeover relay failed: ${e.javaClass.simpleName}", e)
            return finish(RelayEnd.SINK_BROKEN, streamFrames)
        } finally {
            runCatching { pcmIn.close() }
            runCatching { ctlIn.close() }
            runCatching { sink.close() }
            done.countDown()
        }
    }

    private fun finish(end: RelayEnd, streamFrames: Long): RelayEnd {
        hooks.onEnd(end, streamFrames)
        return end
    }

    /** Blocks on the control pipe until FIRST is decoded; events that came after it in the same read stay in [pending]. */
    private fun readFirst(decoder: TakeoverCtl.Decoder, pending: ArrayDeque<TakeoverCtl.Event>): TakeoverCtl.Event.First? {
        val b = ByteArray(TakeoverCtl.RECORD_BYTES * 4)
        while (true) {
            val n = ctlIn.read(b, 0, b.size)
            if (n < 0) return null
            val events = decoder.feed(b, n)
            if (decoder.invalid) return null
            val first = events.firstOrNull()
            if (first != null) {
                if (first !is TakeoverCtl.Event.First) return null
                pending.addAll(events.drop(1))
                return first
            }
        }
    }

    /** Writes the recording's shape; counts the stream's output frames (rate-converted, gap zeros included). */
    private inner class Out(private val streamChannels: Int, private val streamRate: Int) {
        private val resampler = if (streamRate != targetRate) PcmResampler(targetChannels, streamRate, targetRate) else null
        private val conv = ByteArray(CHUNK_BYTES * 2)
        var streamOutFrames = 0L

        fun write(pcm: ByteArray, len: Int) {
            val n = PcmChannelConverter.convert(pcm, len, streamChannels, targetChannels, conv)
            val bytes = if (resampler == null) { sink.write(conv, 0, n); n } else resampler.process(conv, n).let { sink.write(it, 0, it.size); it.size }
            streamOutFrames += bytes / (2 * targetChannels)
        }

        fun writeZeroFrames(frames: Long) {
            var left = frames * 2L * targetChannels
            val zeros = ByteArray(minOf(left, ZERO_CHUNK.toLong()).toInt().coerceAtLeast(0))
            while (left > 0) {
                val n = minOf(left, zeros.size.toLong()).toInt()
                sink.write(zeros, 0, n); left -= n
            }
            streamOutFrames += frames
        }
    }

    private companion object {
        const val TAG = "CV:TakeoverRelay"
        const val CHUNK_BYTES = 8192
        const val ZERO_CHUNK = 8192
        const val GO_WAIT_MS = 6_000L
    }
}
