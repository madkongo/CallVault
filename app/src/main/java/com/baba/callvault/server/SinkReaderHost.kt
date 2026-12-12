/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.SwitchThresholds
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The loopback sink as the reader sees it: mono-or-stereo PCM-16 at its own rate, and its clock. */
internal interface SinkSource {
    val sampleRate: Int
    val channels: Int

    /** A blocking read of up to [len] shorts into [buf] at [off]; negative on an error. */
    fun read(buf: ShortArray, off: Int, len: Int): Int

    /** A read that never blocks: 0 when nothing is ready, negative on an error. The probe uses it, so its time bound holds even when the sink stalls (r6 Kotlin M4). Defaults to [read]. */
    fun readNow(buf: ShortArray, off: Int, len: Int): Int = read(buf, off, len)

    /** (BOOTTIME nanos, frame position) from `getTimestamp`, or null. */
    fun timestamp(): Pair<Long, Long>?

    fun stop()
    fun release()
}

/**
 * Cuts a sink's PCM into the composite's 20 ms mono slots at VOICE_CALL's rate, each with the BOOTTIME time it was captured (design §4.2a). Linear resampling
 * when the rates differ (the sink is 48 kHz mono; VOICE_CALL usually is too). The first chunk's time starts the slot grid; a chunk that arrives more than a slot
 * away from where the grid says it should be (the sink lagged or its timestamp moved) re-bases the grid on it, so the slots stay on the sink's real clock.
 * One reader thread only.
 */
internal class SinkSlicer(private val sinkRate: Int, private val sinkChannels: Int, private val rate: Int) {
    class Slot(val atMs: Long, val mono: ShortArray)

    private val slotFrames = rate * SwitchThresholds.ENVELOPE_HOP_MS / 1000
    private val step = sinkRate.toDouble() / rate // input frames per output frame
    private var pos = 0.0 // position of the next output frame in the pending input, in input frames
    private var pending = ShortArray(0) // mono at sinkRate
    private var outFrame = 0L
    private var baseMs = Long.MIN_VALUE
    private var cur = ShortArray(slotFrames)
    private var curFill = 0

    /** [pcm] holds [len] shorts (frames * [sinkChannels]) captured from [startMs]. Returns the slots completed by it. */
    fun push(startMs: Long, pcm: ShortArray, len: Int): List<Slot> {
        val frames = len / sinkChannels
        if (frames == 0) return emptyList()
        if (baseMs == Long.MIN_VALUE || kotlin.math.abs(startMs - (baseMs + (outFrame + curFill) * 1000L / rate)) > SwitchThresholds.ENVELOPE_HOP_MS) {
            // The first chunk, or the sink's clock moved by more than a slot: the grid starts again here (the half slot under way is dropped, never moved).
            baseMs = startMs; outFrame = 0; curFill = 0; pos = 0.0; pending = ShortArray(0)
        }
        val mono = ShortArray(pending.size + frames)
        System.arraycopy(pending, 0, mono, 0, pending.size)
        for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until sinkChannels) sum += pcm[f * sinkChannels + c]
            mono[pending.size + f] = (sum / sinkChannels).toShort()
        }
        val out = ArrayList<Slot>()
        // Ends when the input is used up: each pass makes one output frame, and the position only grows.
        while (pos + 1 < mono.size) {
            val i = pos.toInt(); val frac = pos - i
            cur[curFill++] = (mono[i] * (1 - frac) + mono[i + 1] * frac).toInt().toShort()
            pos += step
            if (curFill == slotFrames) {
                out += Slot(baseMs + outFrame * 1000L / rate, cur)
                outFrame += slotFrames; cur = ShortArray(slotFrames); curFill = 0
            }
        }
        val keep = pos.toInt().coerceIn(0, mono.size)
        pending = mono.copyOfRange(keep, mono.size)
        pos -= keep
        return out
    }
}

/**
 * The real sink host (design §4.2, §2.3): ONE thread `cv-sink-read` per open sink. It opens the loopback sink, reads it into 20 ms slots and hands them to the
 * composite's hold ([CallComposite.pushSink]), and every [SwitchThresholds.PLAYER_POLL_MS] reads the live voice-communication player uids (bounded, never
 * unbounded) and hands the result in ([CallComposite.onPlayerPoll]); a read that fails is a failed read, which closes the sink. The first poll happens before the first
 * slot is read, so no sample ever waits for a read that has not been tried.
 *
 * Lifecycle: [open] starts the thread and waits for the sink to be open (bounded by [openWaitMs]); on a timeout the thread is told to give up and disposes whatever it
 * opens late. [close] never waits for the thread: it sets the flag and releases the record through its take-once cell, which also unblocks a read in progress; the thread
 * ends on its own. The thread may itself be the caller of [close] (a foreign player closes the sink from the poll), so [close] must not join it.
 */
internal class SinkReaderHost(
    private val rate: Int,
    private val openSink: () -> SinkSource?,
    private val readUids: () -> List<Int>?,
    private val nowMs: () -> Long,
    private val openWaitMs: Long = OPEN_WAIT_MS,
    private val pollMs: Long = SwitchThresholds.PLAYER_POLL_MS,
    private val startThread: (Runnable) -> Unit = { r -> Thread(r, "cv-sink-read").apply { isDaemon = true }.start() },
) : SinkHost {
    private class Run {
        val opened = CountDownLatch(1)
        val source = AtomicReference<SinkSource?>(null)
        val stop = AtomicBoolean(false)
        @Volatile var openedOk = false
    }

    private val current = AtomicReference<Run?>(null)

    override fun open(composite: CallComposite): SwitchCode {
        val run = Run()
        if (!current.compareAndSet(null, run)) return SwitchCode.OK // a sink is already open (the composite asked twice)
        try {
            startThread { read(run, composite) }
        } catch (t: Throwable) {
            current.compareAndSet(run, null)
            AppLogger.w(TAG, "sink reader thread could not start: ${t.javaClass.simpleName}")
            return SwitchCode.ERROR
        }
        val answered = runCatching { run.opened.await(openWaitMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (answered && run.openedOk) return SwitchCode.OK
        // Not open in time (or refused): the thread disposes whatever arrives late, and nothing stays registered.
        run.stop.set(true)
        current.compareAndSet(run, null)
        runCatching { run.source.getAndSet(null)?.let { dispose(it) } }
        return if (answered) SwitchCode.UNAVAILABLE else SwitchCode.REFUSED_TIMEOUT
    }

    override fun close() {
        val run = current.getAndSet(null) ?: return
        run.stop.set(true)
        runCatching { run.source.getAndSet(null)?.let { dispose(it) } }
    }

    override fun finalPoll(composite: CallComposite) {
        if (current.get() == null) return
        val start = nowMs()
        val uids = boundedRead()
        composite.onPlayerPoll(start, uids)
    }

    private fun boundedRead(): List<Int>? = runCatching { readUids() }.getOrNull()

    private fun dispose(s: SinkSource) {
        runCatching { s.stop() }
        runCatching { s.release() }
    }

    /** The thread body: open, then read and poll until told to stop or the sink fails. */
    private fun read(run: Run, composite: CallComposite) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val source = runCatching { openSink() }.getOrNull()
        if (source == null) { run.opened.countDown(); current.compareAndSet(run, null); return }
        run.source.set(source)
        if (run.stop.get()) { // the opener gave up while we were opening: dispose it here, on the thread that made it
            run.source.getAndSet(null)?.let { dispose(it) }
            run.opened.countDown()
            return
        }
        run.openedOk = true
        run.opened.countDown()
        val slicer = SinkSlicer(source.sampleRate, source.channels, rate)
        val chunk = ShortArray(source.sampleRate * source.channels * CHUNK_MS / 1000)
        var lastPollMs = Long.MIN_VALUE
        var framesRead = 0L
        var sinceStamp = 0
        val clock = com.baba.callvault.services.recording.callswitch.StreamClock(source.sampleRate)
        var lost = false
        var zeroReads = 0
        try {
            // Ends when the sink is closed (the flag), fails, or the read is unblocked by the release.
            while (!run.stop.get()) {
                val now = nowMs()
                if (lastPollMs == Long.MIN_VALUE || now - lastPollMs >= pollMs) {
                    lastPollMs = now
                    composite.onPlayerPoll(now, boundedRead())
                    if (run.stop.get()) break
                }
                val n = source.read(chunk, 0, chunk.size)
                if (n < 0) { lost = !run.stop.get(); break }
                if (n == 0) {
                    // A sink that keeps returning nothing is a lost far candidate, never a spin (r5 Kotlin M4): paused between reads, and given up on after a bounded run of them.
                    if (++zeroReads >= MAX_ZERO_READS) { lost = !run.stop.get(); break }
                    runCatching { Thread.sleep(ZERO_READ_PAUSE_MS) }
                    continue
                }
                zeroReads = 0
                val frames = n / source.channels
                // Placed by the sink's own refreshed timestamp (BOOTTIME, design §4.2a); the read moment when it has none.
                if (sinceStamp++ % STAMP_EVERY == 0) clock.refresh(runCatching { source.timestamp() }.getOrNull())
                val startMs = clock.place(framesRead, nowMs() * 1_000_000L, frames).nanos / 1_000_000L
                framesRead += frames
                for (slot in slicer.push(startMs, chunk, n)) composite.pushSink(slot.atMs, slot.mono)
            }
        } catch (t: Throwable) {
            lost = !run.stop.get()
            AppLogger.w(TAG, "sink reader failed: ${t.javaClass.simpleName}")
        } finally {
            run.source.getAndSet(null)?.let { dispose(it) }
            current.compareAndSet(run, null)
            // A read error that nobody asked for is a far-candidate event (SINK_LOST): the far side falls back to VOICE_CALL's, the capture goes on.
            if (lost) composite.onSinkLost()
        }
    }

    companion object {
        private const val TAG = "CV:SinkReader"
        const val OPEN_WAIT_MS = 1_000L
        private const val CHUNK_MS = 20
        private const val STAMP_EVERY = 25
        const val MAX_ZERO_READS = 200
        const val ZERO_READ_PAUSE_MS = 5L
    }
}
