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

/** What the encode loop leaves for the session to publish: the capture's levels and its speaker turns (both empty when unavailable). */
internal class EncodeResult(val levelsLine: String, val speakerTurns: String)

/**
 * Takes PCM from [queue], feeds it to [pump], and measures it, until the reader has finished and the queue is drained (moved out of
 * the session so a JVM test can run it over a scripted queue and a fake codec). Standard synchronous MediaCodec drive behind
 * [EncoderPump]: a monotonic sample-count PTS per queued chunk. Everything here may stall without costing audio: the queue is in front.
 */
internal class DirectEncodeLoop(
    private val queue: CaptureChunkQueue,
    private val pump: EncoderPump,
    private val captureChannels: Int,
    private val encodeChannels: Int,
    private val liveRun: LiveCaptureZeroRun.Session,
    private val readerFinished: () -> Boolean,
    private val faults: DebugFaults.Set,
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
        var totalFrames = 0L
        if (faults.has(DebugFaults.Fault.ENC_FEED_STALL)) runCatching { Thread.sleep(faults.ms(DebugFaults.Fault.ENC_FEED_STALL)) }
        // PCM-16: 2 bytes per sample per channel, matching what we feed the encoder. Getting this wrong
        // for stereo would run the timestamps at twice real time.
        val bytesPerFrame = 2 * encodeChannels

        while (true) {
            val chunk = queue.take(TAKE_TIMEOUT_MS)
            if (chunk == null) {
                if (readerFinished()) break // reader gone and nothing left in the queue
                continue
            }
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
            // buffer) and retries, MAX_FEED_ATTEMPTS times, then drops this one chunk and counts it (issue #28: a drop must
            // not splice the timeline, so totalFrames moves only for a queued chunk). A codec that frees nothing for
            // EncoderPump.FEED_WEDGE_MS is wedged: later chunks are dropped at once, and the finish says the tail is unconfirmed.
            val fed = pump.feed(buf, len, totalFrames * 1_000_000L / DirectCaptureConfig.SAMPLE_RATE, maxAttempts = MAX_FEED_ATTEMPTS)
            if (fed == EncoderPump.Feed.QUEUED || fed == EncoderPump.Feed.RECOVERED) totalFrames += len / bytesPerFrame
            queue.recycle(chunk)
        }

        // Silent when nothing went wrong, which is the normal case on every device we have.
        if (pump.recoveredChunks > 0 || pump.droppedChunks > 0) {
            AppLogger.i(
                TAG,
                "Encoder feed: recovered ${pump.recoveredChunks} chunk(s) by draining and retrying, " +
                    "dropped ${pump.droppedChunks} after $MAX_FEED_ATTEMPTS attempts (wedged=${pump.isWedged})",
            )
        }

        // Published like the turns, and for the same reason; the app reads it from captureDiagnostics().
        val levels = runCatching { CaptureLevels.wireText(meter.levels()) }.getOrDefault("")
        // The turns are encoded before finalising, so stop() finds them once it has joined this thread.
        var turns = ""
        if (speakers != null) {
            runCatching { turns = SpeakerTurnCodec.encode(speakers.finish()) }
                .onFailure { AppLogger.w(TAG, "Could not encode speaker turns: ${it.message}") }
        }
        return EncodeResult(levels, turns)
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
    }
}
