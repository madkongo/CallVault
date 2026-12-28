/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.speakers.SpeakerTurnCodec
import com.baba.callvault.server.speakers.SpeakerTurnDetector
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.PcmDownmix

/** What the fill did, for the call's `direct gaps` line (BabApps #571): numbers only. */
internal class GapStats(
    val filledUnseenFrames: Long,
    val filledDroppedFrames: Long,
    val zeroPiecesDropped: Long,
    val splicedFrames: Long,
    val spans: List<GapFill.Span>,
) {
    companion object { val NONE = GapStats(0L, 0L, 0L, 0L, emptyList()) }
}

/** What the encode loop leaves for the session to publish: the capture's levels, its speaker turns (both empty when unavailable) and what the fill did. */
internal class EncodeResult(val levelsLine: String, val speakerTurns: String, val gaps: GapStats = GapStats.NONE)

/**
 * Takes PCM from [queue], feeds it to [pump], and measures it, until the reader has finished and the queue is drained (moved out of
 * the session so a JVM test can run it over a scripted queue and a fake codec). Standard synchronous MediaCodec drive behind
 * [EncoderPump]: a monotonic sample-count PTS per queued chunk. Everything here may stall without costing audio: the queue is in front.
 *
 * Time the capture lost (a chunk the full queue dropped, a dead record, the composite's gaps) arrives as `gapBefore` on the next entry, or as
 * a gap-only entry, and is written as silence by [GapFill] before the next real chunk, so the file stays on the call's clock (BabApps #571).
 */
internal class DirectEncodeLoop(
    private val queue: CaptureChunkQueue,
    private val pump: EncoderPump,
    private val captureChannels: Int,
    private val encodeChannels: Int,
    private val liveRun: LiveCaptureZeroRun.Session,
    private val readerFinished: () -> Boolean,
    private val faults: DebugFaults.Set,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** True once a stop has begun (the session's stop flag, or the end of the call): a wait for a gap ticket ends at once on it. */
    private val stopping: () -> Boolean = { false },
) {

    fun run(): EncodeResult {
        val mono = ByteArray(DirectCaptureConfig.READ_CHUNK_BYTES / 2)   // downmix target (half the samples of stereo input)
        val stereoCapture = captureChannels == StereoBitRate.STEREO
        // Downmix only a stereo capture that is being encoded mono. Stereo output (#74) feeds it as is.
        val downmix = stereoCapture && encodeChannels == StereoBitRate.MONO
        // Speaker turns come free from the stereo buffer we already hold: the two directions are on
        // separate channels here. Keyed on the CAPTURE, not on the downmix, so stereo output keeps its
        // labels too. Only a stereo capture carries it: a mono route has nothing to compare.
        val speakers = if (stereoCapture) SpeakerTurnDetector(DirectCaptureConfig.SAMPLE_RATE) else null
        // Loudness per channel, from the same buffer and before the same downmix (review N28): whether the call
        // was heard at all. One pass over bytes already in memory. One live-run session per capture: a later capture makes this one's publishes stale (N2-066).
        val meter = CaptureLevelMeter.forLiveRun(captureChannels, DirectCaptureConfig.SAMPLE_RATE, liveRun)
        if (faults.has(DebugFaults.Fault.ENC_FEED_STALL)) runCatching { Thread.sleep(faults.ms(DebugFaults.Fault.ENC_FEED_STALL)) }
        // PCM-16: 2 bytes per sample per channel, matching what we feed the encoder. Getting this wrong
        // for stereo would run the timestamps at twice real time.
        val bytesPerFrame = 2 * encodeChannels
        val captureZeros = ByteArray(GapFill.PIECE_FRAMES * 2 * captureChannels)

        var readerDoneAtMs: Long? = null
        val fill = GapFill(
            encodeBytesPerFrame = bytesPerFrame,
            feed = { zeros, len, pts -> pump.feed(zeros, len, pts, maxAttempts = MAX_FEED_ATTEMPTS) },
            onSilence = { frames ->
                runCatching { meter.acceptGap(frames) }.onFailure { AppLogger.w(TAG, "Level measurement failed; continuing without it: ${it.message}") }
                if (speakers != null) runCatching { speakers.accept(captureZeros, frames * 2 * captureChannels) }
                    .onFailure { AppLogger.w(TAG, "Speaker detection failed; continuing without turns: ${it.message}") }
            },
            expired = { readerDoneAtMs?.let { nowMs() - it >= POST_STOP_FILL_BUDGET_MS } ?: false },
            onSpliced = { frames -> markMissing(meter, frames) },
        )

        while (true) {
            if (readerDoneAtMs == null && readerFinished()) readerDoneAtMs = nowMs()
            val chunk = queue.take(TAKE_TIMEOUT_MS)
            if (chunk == null) {
                if (readerFinished() && queue.isClosed) break // reader gone, queue closed, nothing left in it
                continue
            }
            fill.oweUnseen(chunk.gapBefore)
            chunk.ticket?.let { fill.oweUnseen(settleTicket(it, queue.depth)); if (it.isResolved) markMissing(meter, it.markedFrames) }
            fill.pay()
            markMissing(meter, chunk.splice) // call time not in the file, marked before this entry's audio (design D17)
            if (chunk.length > 0) feedChunk(chunk, fill, meter, speakers, downmix, mono, bytesPerFrame)
            queue.recycle(chunk)
        }
        // What the queue was still holding back when it closed, paid inside the post-stop budget.
        if (readerDoneAtMs == null) readerDoneAtMs = nowMs()
        fill.oweUnseen(queue.tailGap)
        fill.pay()
        markMissing(meter, queue.encoderTailSplice())

        // Silent when nothing went wrong, which is the normal case on every device we have.
        if (pump.recoveredChunks > 0 || pump.droppedChunks > 0) {
            AppLogger.i(
                TAG,
                "Encoder feed: recovered ${pump.recoveredChunks} chunk(s) by draining and retrying, " +
                    "dropped ${pump.droppedChunks} after $MAX_FEED_ATTEMPTS attempts (wedged=${pump.isWedged})",
            )
        }
        if (fill.splicedFrames > 0L) AppLogger.w(TAG, "Silence not written: ${fill.splicedFrames * 1000L / DirectCaptureConfig.SAMPLE_RATE} ms (codec refused silence, wedged or the stop budget ran out)")

        // Published like the turns, and for the same reason; the app reads it from captureDiagnostics().
        val levels = runCatching { CaptureLevels.wireText(meter.levels().copy(encodeChannels = encodeChannels)) }.getOrDefault("")
        // The turns are encoded before finalising, so stop() finds them once it has joined this thread.
        var turns = ""
        if (speakers != null) {
            runCatching { turns = SpeakerTurnCodec.encode(speakers.finish()) }
                .onFailure { AppLogger.w(TAG, "Could not encode speaker turns: ${it.message}") }
        }
        return EncodeResult(
            levels, turns,
            GapStats(fill.filledUnseenFrames, fill.filledDroppedFrames, fill.zeroPiecesDropped, fill.splicedFrames, fill.spans()),
        )
    }

    /**
     * Waits (in 100 ms steps, a bounded count) for the reader to decide a gap ticket, from the moment this loop reaches it. The cap keeps the
     * queue from overflowing meanwhile: the reader goes on offering chunks behind the ticket, so the wait is at most the ticket's own limit plus
     * a second, and less when the queue is already deep. It ends at once when the reader has finished or a stop has begun. On expiry the ticket
     * is abandoned (the reader will say so in its line) and nothing is written for it. Returns the frames to owe as silence.
     */
    private fun settleTicket(ticket: CaptureChunkQueue.GapTicket, depth: Int): Long {
        val room = (DirectCaptureConfig.QUEUE_CAPACITY_CHUNKS - depth - TICKET_QUEUE_MARGIN_CHUNKS).coerceAtLeast(0)
        val capMs = minOf(TICKET_LIMIT_MS, room * CHUNK_MS_X10 / 10L)
        val steps = (capMs / TICKET_STEP_MS).toInt()
        repeat(steps) {
            if (!ticket.isPending || readerFinished() || stopping()) return@repeat
            ticket.await(TICKET_STEP_MS)
        }
        if (ticket.isPending) {
            if (ticket.tryAbandon()) {
                AppLogger.w(TAG, "A gap was not decided in time and is written as nothing (queue depth $depth)")
                return 0L
            }
        }
        return if (ticket.isResolved) ticket.frames else 0L
    }

    /** GAP windows for [frames] of call time that are not in the file; a meter fault costs the levels, never the file. */
    private fun markMissing(meter: CaptureLevelMeter, frames: Long) {
        if (frames <= 0L) return
        runCatching { meter.acceptSplice(frames) }.onFailure { AppLogger.w(TAG, "Level measurement failed; continuing without it: ${it.message}") }
    }

    private fun feedChunk(
        chunk: CaptureChunkQueue.Chunk,
        fill: GapFill,
        meter: CaptureLevelMeter,
        speakers: SpeakerTurnDetector?,
        downmix: Boolean,
        mono: ByteArray,
        bytesPerFrame: Int,
    ) {
        val pcm = chunk.bytes
        val read = chunk.length

        runCatching { meter.accept(pcm, read) }
            .onFailure { AppLogger.w(TAG, "Level measurement failed; continuing without it: ${it.message}") }

        // Read the channels BEFORE the downmix averages them away. Guarded: a recording that works
        // is worth more than a label, so a fault here must cost the turns and nothing else.
        if (speakers != null) {
            runCatching { speakers.accept(pcm, read) }
                .onFailure { AppLogger.w(TAG, "Speaker detection failed; continuing without turns: ${it.message}") }
        }

        // Mono output: downmix a stereo capture (average L+R). A mono capture, or stereo output,
        // goes to the encoder as captured.
        val (buf, len) = if (downmix) mono to PcmDownmix.stereoToMono(pcm, read, mono) else pcm to read

        // Never drop a chunk just because the encoder was momentarily busy: the pump drains (which frees an input
        // buffer) and retries, MAX_FEED_ATTEMPTS times, then gives up on this one chunk and counts it. A chunk it gives up on is owed
        // back as silence before the next one (BabApps #571), so the file keeps the call's clock; the meter and the speakers saw it
        // already. A codec that frees nothing for EncoderPump.FEED_WEDGE_MS is wedged: later chunks are dropped at once, and the
        // finish says the tail is unconfirmed.
        val fed = pump.feed(buf, len, fill.nextPtsUs(), maxAttempts = MAX_FEED_ATTEMPTS)
        fill.chunkFed(fed, len / bytesPerFrame)
    }

    companion object {
        private const val TAG = "CV:DirectCapture"

        /**
         * How many drain-and-retry attempts a chunk gets before it is given up on.
         *
         * Bounded on purpose. The equivalent loop in HandoffEncoder is unbounded, which is fine
         * until an encoder wedges: then it spins the capture thread forever while the AudioRecord
         * ring overruns behind it, and a crackle becomes a dead recording. Three attempts, each
         * after a drain that frees a buffer, comfortably covers a codec that is merely busy;
         * anything past that is a codec that is not coming back, and losing one chunk loudly beats
         * losing the call quietly.
         *
         * Verified by measurement, not by reasoning: with a fault injected every 20th chunk on an
         * OP12, 82 of 82 forced failures recovered and none were dropped, and the splice signature
         * present in the un-fixed recording (p = 4.9e-3 at the predicted spacing) was gone
         * (p = 0.92). See docs/dev-notes/2026-09-05-github-issues-25-28-triage.md.
         */
        const val MAX_FEED_ATTEMPTS = 3

        /** How long the encoder waits for a chunk before re-checking whether the reader has finished. */
        const val TAKE_TIMEOUT_MS = 100L

        /** A gap ticket is waited for in steps of this many ms. */
        private const val TICKET_STEP_MS = 100L

        /** The longest wait for a gap ticket: the reader's 3 s limit for the answer plus 1 s, the longest park of the reader. */
        private const val TICKET_LIMIT_MS = 4_000L

        /** Chunks of the queue kept free beside the one waiting for a ticket. */
        private const val TICKET_QUEUE_MARGIN_CHUNKS = 24

        /** One chunk is 21.3 ms of audio; kept in tenths of a ms so the cap stays an integer. */
        private const val CHUNK_MS_X10 = 213L

        /**
         * After the reader has finished, the encoder writes the silence it still owes within this much wall-clock time; what is left is counted
         * as spliced and logged. 20 s plus the worst case of the pump's finish (`EncoderPump.FINISH_WORST_MS`, 5 s) is 25 s, under the app's
         * 60 s wait for a late finish. On a healthy codec the whole fill takes milliseconds.
         */
        const val POST_STOP_FILL_BUDGET_MS = 20_000L
    }
}
