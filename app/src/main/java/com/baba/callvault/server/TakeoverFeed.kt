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
) : TakeoverFeedPort {

    private val slot = RecordSlot<TakeoverRecord> { r -> RecordRelease.run({ r.stop() }, { r.release() }) }

    @Volatile private var run: Run? = null

    override fun install(record: TakeoverRecord, allowed: () -> Boolean): Boolean = slot.install(record, allowed)

    override fun start(capture: OpenedCapture, pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor) {
        startStreams(
            capture.record, capture.rate, capture.channels,
            ParcelFileDescriptor.AutoCloseOutputStream(pcmOut), ParcelFileDescriptor.AutoCloseOutputStream(ctlOut),
        )
    }

    /** The thread-starting part, with plain streams so a test drives it with fakes. */
    internal fun startStreams(record: TakeoverRecord, rate: Int, channels: Int, pcm: OutputStream, ctl: OutputStream) {
        val r = Run(record, rate, channels, pcm, ctl)
        run = r
        r.start()
    }

    override fun stop() {
        val r = run
        if (r != null) r.end(TakeoverCtl.EndReason.STOP) else releaseSlot()
    }

    /** The platform restored or re-routed the record's track: a hint that re-arms the app's gate (the loss itself is measured). */
    fun noteRestored() {
        trace.note(TakeoverTrace.Event.RESTORED)
        run?.noteRestored()
    }

    /** Empties the slot and releases what was in it, exactly once; true when this call did it. */
    private fun releaseSlot(): Boolean {
        val record = slot.take() ?: return false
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
    ) {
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
            Thread(::readLoop, "cv-takeover-read").apply { isDaemon = true }.start()
            Thread(::writeLoop, "cv-takeover-write").apply { isDaemon = true }.start()
        }

        /** The first end wins; it takes the record (which also unblocks a read that is waiting). Returns true when this call set the reason. */
        fun end(reason: TakeoverCtl.EndReason): Boolean {
            val first = ended.compareAndSet(null, reason)
            releaseSlot()
            return first
        }

        fun noteRestored() { events.add(TakeoverCtl.Event.Restored(framesQueued)) }

        private fun readLoop() {
            val buf = ByteArray(chunkBytes)
            var framesRead = 0L
            var firstSent = false
            var zeroReads = 0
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
                        events.add(TakeoverCtl.Event.Gap(framesQueued, lost, TakeoverCtl.GapKind.OVERRUN))
                    }
                    if (queue.offer(buf, whole)) {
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
                readerDone.set(true)
                queue.close()
            }
        }

        /** FIRST: when the first frame was captured on CLOCK_BOOTTIME, MEASURED from the server's position when it can be, else the reader's clock. */
        private fun first(frames: Long): TakeoverCtl.Event.First {
            val ts = runCatching { record.timestamp() }.getOrNull()
            if (ts == null) trace.note(TakeoverTrace.Event.TS_UNAVAILABLE)
            val perFrameNs = 1_000_000_000L / rate
            return if (ts != null) TakeoverCtl.Event.First(ts.nanoTime - ts.framePosition * perFrameNs, true, rate, channels)
            else TakeoverCtl.Event.First(boottimeNanos() - frames * perFrameNs, false, rate, channels)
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
                if (!endedByPipe) runCatching { ctl.write(TakeoverCtl.encode(TakeoverCtl.Event.End(written, reason))) }
                runCatching { pcm.close() }
                runCatching { ctl.close() }
                end(TakeoverCtl.EndReason.STOP) // a no-op when a reason is set; frees the slot if the reader never ended it
                trace.note(TakeoverTrace.Event.FEED_END, reason, written, queue.droppedChunks)
            }
        }
    }

    companion object {
        private const val TAG = "CV:TakeoverFeed"
        const val CHUNK_MS = 40
        /** About 10 s of 40 ms chunks (design §3.3 step 9): beyond it chunks are dropped and counted. */
        const val QUEUE_CHUNKS = 250
        private const val TAKE_MS = 100L
        private const val MAX_EMPTY_READS = 200
    }
}
