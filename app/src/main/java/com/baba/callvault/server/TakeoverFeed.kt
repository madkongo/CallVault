/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.ParcelFileDescriptor
import com.baba.callvault.utils.AppLogger
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The record's slot and the two threads that stream it to the app (G02-D2, design W5-G02-D2 r3.1 §3.3 steps 8-9, §3.4).
 *
 *  - `cv-takeover-read`: blocking `AudioRecord.read` in 40 ms chunks into a [CaptureChunkQueue] (10 s deep; a full queue drops the
 *    chunk and says so with a DROP gap, never blocks the read). It measures lost audio ([TakeoverLossDetect]) and queues control events.
 *  - `cv-takeover-write`: queue to the PCM pipe, with every control event whose frame has come, written BEFORE the PCM it refers to.
 *
 * Why two threads: the read must never wait on a pipe the app is slow to drain (the ring holds ~80 ms). Both are daemon threads that end
 * when the record is released; each is named for the thread-name list and the threading ratchet.
 *
 * Any end (a stop, a read error, EPIPE) takes the record from the slot ONCE, releases it, and writes `END(reason)` after the last PCM.
 * The stop path never waits: it takes the record (µs) and the writer finishes on its own.
 */
internal class TakeoverFeed(
    private val trace: TakeoverTrace,
    private val onEnded: () -> Unit,
    private val nanoClock: () -> Long = System::nanoTime,
    private val boottimeNanos: () -> Long = android.os.SystemClock::elapsedRealtimeNanos,
    /** Where a K1 composite is registered while its stream runs, so `switchCallSource` finds it (G02-D3). */
    private val holder: CompositeHolder? = null,
    /** How an end of a pipe becomes a stream. Real by default; a test over a fake audio world gives one that does not need an OS pipe (a JVM test's pipes are not blocking). */
    private val outputOf: (ParcelFileDescriptor) -> OutputStream = { ParcelFileDescriptor.AutoCloseOutputStream(it) },
) : TakeoverFeedPort {

    private val slot = RecordSlot<TakeoverRecord> { r -> RecordRelease.run({ r.stop() }, { r.release() }) }

    private val runRef = AtomicReference<Run?>(null)

    override fun install(record: TakeoverRecord, allowed: () -> Boolean): Boolean = slot.install(record, allowed)

    override fun start(capture: OpenedCapture, pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor) {
        startStreams(
            capture.record, capture.rate, capture.channels,
            outputOf(pcmOut), outputOf(ctlOut),
            capture.composite,
        )
    }

    /** The thread-starting part, with plain streams so a test drives it with fakes. */
    internal fun startStreams(record: TakeoverRecord, rate: Int, channels: Int, pcm: OutputStream, ctl: OutputStream, composite: CallComposite? = null) {
        val r = Run(record, rate, channels, pcm, ctl, composite)
        runRef.set(r)
        try {
            composite?.let { holder?.set(it) }
            r.start()
        } catch (t: Throwable) {
            composite?.let { c -> holder?.clear(c) ?: c.closeCandidate() }
            // Thread.start can throw an Error (OOM): the record must not stay started and the pipes must not stay open (r2 Kotlin LOW).
            trace.note(TakeoverTrace.Event.FEED_END, TakeoverCtl.EndReason.READ_ERROR)
            r.end(TakeoverCtl.EndReason.READ_ERROR)
            runCatching { pcm.close() }
            runCatching { ctl.close() }
            throw t
        }
    }

    /**
     * The stop path: ends the current run (its OWN record), then releases a record that was installed but whose threads never started (a stop
     * between install and start). Both are take-once; neither can take another run's record (r2 M5).
     */
    override fun stop() {
        runRef.get()?.end(TakeoverCtl.EndReason.STOP)
        releaseInstalled()
    }

    /** The platform restored or re-routed the record's track: a hint that re-arms the app's gate (the loss itself is measured). */
    fun noteRestored() {
        trace.note(TakeoverTrace.Event.RESTORED)
        runRef.get()?.noteRestored()
    }

    /** Releases whatever is installed and not owned by a started run, exactly once; true when this call did it. */
    private fun releaseInstalled(): Boolean = release(slot.take())

    /** Releases exactly [record] when it is still the slot's, exactly once: a run's end touches only its own record (r2 M5, Kotlin M1). */
    private fun releaseOwn(record: TakeoverRecord): Boolean = release(slot.take(record))

    private fun release(taken: TakeoverRecord?): Boolean {
        val record = taken ?: return false
        RecordRelease.run({ record.stop() }, { record.release() })
        onEnded()
        return true
    }

    private inner class Run(
        private val record: TakeoverRecord,
        private val rate: Int,
        private val channels: Int,
        private val pcm: OutputStream,
        private val ctl: OutputStream,
        private val composite: CallComposite? = null,
    ) {
        /** The composite's stage between the record and the queue: VOICE_CALL in, composed stereo and its events out (null for a plain takeover). */
        private val driver = composite?.let { CompositeDriver(it, rate, boottimeNanos) }
        private val frameBytes = 2 * channels
        private val chunkFrames = rate * CHUNK_MS / 1000
        private val chunkBytes = chunkFrames * frameBytes
        private val queue = CaptureChunkQueue(chunkBytes, QUEUE_CHUNKS)
        private val events = ConcurrentLinkedQueue<TakeoverCtl.Event>()
        private val ended = AtomicReference<TakeoverCtl.EndReason?>(null)
        private val readerDone = AtomicBoolean(false)
        @Volatile private var framesQueued = 0L
        private val detect = TakeoverLossDetect(rate, runCatching { record.bufferSizeInFrames }.getOrDefault(0))
        private val faults = DebugFaults.current() // debug builds only; read once per capture, never per chunk
        private val diesAfterNs = if (faults.has(DebugFaults.Fault.TAKEOVER_FEED_DIES)) (faults.ms(DebugFaults.Fault.TAKEOVER_FEED_DIES).takeIf { it > 0 } ?: 5_000L) * 1_000_000L else Long.MAX_VALUE
        private val silent = faults.has(DebugFaults.Fault.TAKEOVER_SILENT)
        private val startedNs = nanoClock()

        fun start() {
            threadStartFault?.invoke()
            Thread(::readLoop, "cv-takeover-read").apply { isDaemon = true }.start()
            threadStartFault?.invoke()
            Thread(::writeLoop, "cv-takeover-write").apply { isDaemon = true }.start()
        }

        /** The first end wins; it takes the record (which also unblocks a read that is waiting). Returns true when this call set the reason. */
        fun end(reason: TakeoverCtl.EndReason): Boolean {
            val first = ended.compareAndSet(null, reason)
            releaseOwn(record)
            runRef.compareAndSet(this, null) // a finished run is not "the current run" any more
            return first
        }

        fun noteRestored() { events.add(TakeoverCtl.Event.Restored(framesQueued)) }

        /** What the composite sent out, in order: PCM into the queue (in whole chunks), a far change or a lost span as a control event at the exact frame. */
        private fun emit(parts: List<DrivenPart>) {
            for (part in parts) when (part) {
                is DrivenPart.Pcm -> {
                    var off = 0
                    while (off < part.bytes.size) {
                        val n = minOf(chunkBytes, part.bytes.size - off)
                        val piece = if (off == 0 && n == part.bytes.size) part.bytes else part.bytes.copyOfRange(off, off + n)
                        val frames = (n / frameBytes).toLong()
                        if (queue.offer(piece, n)) framesQueued += frames
                        else {
                            trace.note(TakeoverTrace.Event.LOST, TakeoverCtl.GapKind.DROP, frames * 1000L / rate)
                            events.add(TakeoverCtl.Event.Gap(framesQueued, frames, TakeoverCtl.GapKind.DROP))
                        }
                        off += n
                    }
                }
                is DrivenPart.Swap -> events.add(TakeoverCtl.Event.Swapped(framesQueued, part.gapFrames, part.far == FarSrc.SINK, 1 - (composite?.nearCh ?: 0), part.carryHeard))
                is DrivenPart.Gap -> events.add(TakeoverCtl.Event.Gap(framesQueued, part.frames, TakeoverCtl.GapKind.OVERRUN))
                is DrivenPart.Splice -> Unit // the takeover never splices: it carries no gaps of its own (design D3)
            }
        }

        /** The composite's end, once, on the reader thread: one last bounded player read, everything still held leaves (unverified far as zeros), and the sink goes. */
        private fun finishComposite() {
            val c = composite ?: return
            runCatching { c.sinkHostFinalPoll() }
            runCatching { driver?.finish()?.let { emit(it) } }
            if (holder != null) holder.clear(c) else c.closeCandidate()
        }

        private fun readLoop() {
            val buf = ByteArray(chunkBytes)
            var framesRead = 0L
            var firstSent = false
            var zeroReads = 0
            var chunksRead = 0L
            try {
                while (ended.get() == null) {
                    val n = record.read(buf, 0, chunkBytes)
                    if (n < 0) {
                        // A read that fails because a stop released the record is the stop's, not an error: only the first end is said.
                        if (ended.get() == null) trace.note(TakeoverTrace.Event.FEED_END, TakeoverCtl.EndReason.READ_ERROR, n.toLong())
                        end(TakeoverCtl.EndReason.READ_ERROR)
                        break
                    }
                    val whole = n - n % frameBytes
                    if (whole == 0) {
                        // A read that returns nothing again and again is not a capture: ended, never spun on.
                        if (++zeroReads >= MAX_EMPTY_READS) { end(TakeoverCtl.EndReason.READ_ERROR); break }
                        continue
                    }
                    zeroReads = 0
                    val now = nanoClock()
                    if (now - startedNs >= diesAfterNs) { end(TakeoverCtl.EndReason.READ_ERROR); break } // the debug fault: the read dies
                    if (silent) java.util.Arrays.fill(buf, 0, whole, 0) // the debug fault: a capture of exact zeros
                    val frames = (whole / frameBytes).toLong()
                    framesRead += frames
                    if (!firstSent) {
                        events.add(first(frames)); firstSent = true
                    }
                    val lost = detect.sample(framesRead, now)
                    if (lost > 0L) {
                        trace.note(TakeoverTrace.Event.LOST, TakeoverCtl.GapKind.OVERRUN, lost * 1000L / rate)
                        // A composite's output runs behind capture time, so a loss goes INTO its timeline (where it happened), not onto the output's current frame.
                        if (driver != null) emit(driver.gap(lost)) else events.add(TakeoverCtl.Event.Gap(framesQueued, lost, TakeoverCtl.GapKind.OVERRUN))
                    }
                    if (driver != null) {
                        if (chunksRead++ % STAMP_EVERY_CHUNKS == 0L) driver.refreshClock(runCatching { record.timestamp() }.getOrNull()?.let { it.nanoTime to it.framePosition })
                        emit(driver.push(buf, whole))
                    } else if (queue.offer(buf, whole)) {
                        framesQueued += frames
                    } else {
                        trace.note(TakeoverTrace.Event.LOST, TakeoverCtl.GapKind.DROP, frames * 1000L / rate)
                        events.add(TakeoverCtl.Event.Gap(framesQueued, frames, TakeoverCtl.GapKind.DROP))
                    }
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "takeover read loop failed: ${e.javaClass.simpleName}")
                end(TakeoverCtl.EndReason.READ_ERROR)
            } finally {
                // The composite's tail (everything still held) leaves BEFORE the queue closes, so a stop loses none of the call (design §1b). A recorder that DIES
                // cannot do this: it loses at most the composite's delay (SwitchThresholds.COMPOSITE_DELAY_MS), which the app counts and logs as a tail.
                finishComposite()
                readerDone.set(true)
                queue.close()
            }
        }

        /**
         * FIRST: when the first frame was captured on CLOCK_BOOTTIME. MEASURED from the server's position only when that position is plausible, else
         * the reader's clock (UNTRUSTED to the app, which then uses its own upper bound). Measured on the OP9 (RingOverrunLedger, 2026-09-05), the
         * position follows what was READ and twice went negative, so a negative or impossible one (more than we read plus the ring, or a time far from
         * now) is never called a measurement (r2 M2).
         */
        private fun first(frames: Long): TakeoverCtl.Event.First {
            val ts = runCatching { record.timestamp() }.getOrNull()
            val perFrameNs = 1_000_000_000L / rate
            val now = boottimeNanos()
            val ringFrames = runCatching { record.bufferSizeInFrames }.getOrDefault(0).toLong().coerceAtLeast(0L)
            val plausible = ts != null && ts.framePosition in 0L..(frames + ringFrames) && kotlin.math.abs(now - ts.nanoTime) <= FIRST_TS_MAX_SKEW_NS
            if (ts == null || !plausible) {
                trace.note(TakeoverTrace.Event.TS_UNAVAILABLE, null, if (ts == null) 0L else 1L)
                return TakeoverCtl.Event.First(now - frames * perFrameNs, false, rate, channels)
            }
            return TakeoverCtl.Event.First(ts.nanoTime - ts.framePosition * perFrameNs, true, rate, channels)
        }

        private fun writeLoop() {
            var written = 0L
            var endedByPipe = false
            try {
                fun drainEvents(upTo: Long) {
                    while (true) {
                        val e = events.peek() ?: return
                        if (e.streamFrame > upTo) return
                        events.poll()
                        ctl.write(TakeoverCtl.encode(e))
                    }
                }
                fun pass(chunk: CaptureChunkQueue.Chunk) {
                    drainEvents(written)
                    pcm.write(chunk.bytes, 0, chunk.length)
                    written += chunk.length / frameBytes
                    queue.recycle(chunk)
                }
                while (true) {
                    val chunk = queue.take(TAKE_MS)
                    if (chunk != null) { pass(chunk); continue }
                    drainEvents(written) // events due at the current frame go out now (FIRST must not wait for the first composed PCM, a second away)
                    if (readerDone.get()) {
                        // The reader may have queued a last chunk between our timeout and its flag: drain what is left.
                        while (true) pass(queue.take(0) ?: break)
                        break
                    }
                }
                drainEvents(Long.MAX_VALUE)
            } catch (e: IOException) {
                // EPIPE: the app is gone or closed its read end. Not a failure of ours: the record is released and the recorder is free.
                endedByPipe = true
                end(TakeoverCtl.EndReason.APP_GONE)
            } catch (e: RuntimeException) {
                AppLogger.w(TAG, "takeover write loop failed: ${e.javaClass.simpleName}")
                endedByPipe = true
                end(TakeoverCtl.EndReason.READ_ERROR)
            } finally {
                val reason = ended.get() ?: TakeoverCtl.EndReason.STOP
                // The trace line is written BEFORE the pipes close: the app reads the trace after it sees the stream end, and a line written after
                // the close could be missed (r2 M4).
                trace.note(TakeoverTrace.Event.FEED_END, reason, written, queue.droppedChunks)
                if (!endedByPipe) runCatching { ctl.write(TakeoverCtl.encode(TakeoverCtl.Event.End(written, reason))) }
                runCatching { pcm.close() }
                runCatching { ctl.close() }
                end(TakeoverCtl.EndReason.STOP) // a no-op when a reason is set; frees the slot if the reader never ended it
            }
        }
    }

    companion object {
        private const val TAG = "CV:TakeoverFeed"

        /** Test seam: called before each thread start, so a test makes `Thread.start` fail with an Error (an OOM). Null in production. */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var threadStartFault: (() -> Unit)? = null
        const val CHUNK_MS = 40
        /** The record's timestamp is read again every this many chunks (about 1 s), as the composite's clock needs (design §4.2a). */
        private const val STAMP_EVERY_CHUNKS = 25L
        /** About 10 s of 40 ms chunks (design §3.3 step 9): beyond it chunks are dropped and counted. */
        const val QUEUE_CHUNKS = 250
        private const val TAKE_MS = 100L
        private const val MAX_EMPTY_READS = 200

        /** A server timestamp whose clock reading is further than this from now is not trusted for FIRST. */
        private const val FIRST_TS_MAX_SKEW_NS = 5_000_000_000L
    }
}
