/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

/**
 * Cuts a recording into [ChunkPlan]-sized windows while it is decoded once, front to back, with no seeking (C122).
 *
 * A recording whose container declares no length cannot be sought: Android's Opus extractor lands every seek at the
 * start, so a pass "from 5:00" decodes nothing. Walking the file once and handing out a window each time enough
 * audio has piled up keeps peak memory at one window (the long-call rule of issue #63) without any seek.
 *
 * The windows sit on the ChunkPlan grid (G10-C r2): window 0 is `[0, windowMs)`, window k ≥ 1 starts at
 * `k × windowMs − overlapMs` ([ChunkPlan.plannedFromMs]), keeps from `k × windowMs` and ends at `(k + 1) × windowMs`, so it
 * is [windowMs] plus its [overlapMs] run-up, exactly like a seekable pass and a cloud container piece. A window is handed
 * out only when it plus [minTailMs] has piled up, so whatever is left when the file ends is at least [minTailMs] of new
 * audio: the same "no short tail" rule as [ChunkPlan.plan], reached without knowing the length. (Before r2 each window was
 * [windowMs] including its run-up, so window k started at `k × (windowMs − overlapMs)` and a pass checkpoint could never
 * match the sequential plan.)
 *
 * Pure bookkeeping over a [PcmShortSink]; no Android. One instance per decode.
 */
internal class SequentialWindows(
    private val windowMs: Long = ChunkPlan.TARGET_CHUNK_MS,
    val overlapMs: Long = ChunkPlan.OVERLAP_MS,
    private val minTailMs: Long = ChunkPlan.MIN_TAIL_MS,
) {
    /**
     * One window, ready to decode: it is the first [samples] samples of the sink (interleaved, all channels).
     * [startMs] is where its audio begins on the call's clock (run-up included); text is trusted from [keepFromMs].
     */
    data class Window(val startMs: Long, val keepFromMs: Long, val endMs: Long, val samples: Int) {
        /** The same window as a [ChunkPlan.Chunk], so [ChunkPlan.stitch] places its segments. */
        fun asChunk(): ChunkPlan.Chunk = ChunkPlan.Chunk(decodeFromMs = startMs, keepFromMs = keepFromMs, endMs = endMs)
    }

    /** Frames dropped from the front of the sink so far; the sink's first frame is this far into the call. */
    private var droppedFrames = 0L
    private var handedOut = 0

    /** How many windows [next] and [finish] have returned. */
    val windowCount: Int get() = handedOut

    private fun frames(ms: Long, sampleRate: Int): Int = (ms * sampleRate / MS_PER_SECOND).toInt()

    /** The next window's length: [windowMs] for the first, [windowMs] plus its run-up after that. */
    private fun windowFrames(sampleRate: Int): Int =
        frames(windowMs, sampleRate) + if (handedOut == 0) 0 else frames(overlapMs, sampleRate)

    /** Whether a window and its minimum tail have piled up, so [next] may be called. */
    fun ready(sink: PcmShortSink, sampleRate: Int, channels: Int): Boolean =
        sampleRate > 0 && channels > 0 &&
            sink.size >= (windowFrames(sampleRate) + frames(minTailMs, sampleRate)).toLong() * channels

    /**
     * The first window of the sink; then drops everything but its run-up. Call only when [ready]. [consume] sees the
     * window while its samples are still in the sink (the first [Window.samples] of [PcmShortSink.array]).
     */
    fun next(
        sink: PcmShortSink,
        sampleRate: Int,
        channels: Int,
        firstOutMs: Long,
        consume: (Window) -> Unit = {},
    ): Window {
        val windowFrames = windowFrames(sampleRate)
        val window = describe(windowFrames, sampleRate, channels, firstOutMs)
        consume(window)
        val overlapFrames = frames(overlapMs, sampleRate).coerceAtMost(windowFrames)
        // The next window starts one run-up before the next grid line: everything but the last run-up goes.
        val dropFrames = windowFrames - overlapFrames
        sink.dropFront(dropFrames * channels)
        droppedFrames += dropFrames
        handedOut++
        return window
    }

    /**
     * Whatever is left when the decode has ended, or null when nothing new is left (an empty decode, or only the
     * run-up of a window already handed out).
     */
    fun finish(sink: PcmShortSink, sampleRate: Int, channels: Int, firstOutMs: Long): Window? {
        if (sampleRate <= 0 || channels <= 0) return null
        val leftFrames = sink.size / channels
        val hasNewAudio = if (handedOut == 0) leftFrames > 0 else leftFrames > frames(overlapMs, sampleRate)
        if (!hasNewAudio) return null
        return describe(leftFrames, sampleRate, channels, firstOutMs).also { handedOut++ }
    }

    private fun describe(frames: Int, sampleRate: Int, channels: Int, firstOutMs: Long): Window {
        val startMs = firstOutMs + droppedFrames * MS_PER_SECOND / sampleRate
        val keepFromMs = if (handedOut == 0) startMs else startMs + overlapMs
        return Window(startMs, keepFromMs, startMs + frames.toLong() * MS_PER_SECOND / sampleRate, frames * channels)
    }

    private companion object {
        const val MS_PER_SECOND = 1_000L
    }
}
