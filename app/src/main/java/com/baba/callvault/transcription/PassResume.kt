/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * The on-device seekable walk with resume (G10 §4.4): every pass is decoded, so the speaker labeller hears the whole call
 * and its turns match an uninterrupted run; a pass the checkpoint already holds is not sent to whisper, its stored
 * segments are used. Each pass whisper finished, with the token clear, is written to the checkpoint.
 *
 * A skipped pass whose decoded start differs from the stored `actualFromMs` is a doubt (the same file and the same seek give
 * the same position, so it means the file or the seek changed): the checkpoint is discarded and the passes before it are
 * decoded again for whisper only (the labeller already heard them), so nothing is ever stitched on a doubt.
 *
 * Pure orchestration over [decode] and [whisper], so it is tested on the JVM; [TranscriptionEngine] gives it the real
 * decode and native pass.
 */
internal class PassResume(
    private val session: PassCheckpoint.Session?,
    private val plan: List<ChunkPlan.Chunk>,
) {
    class Slice(val startMs: Long, val audio: FloatArray)

    /** How many passes came from the checkpoint; 0 after a doubt or with none. The runner skips `recordSpeed` when > 0 (M8). */
    var resumed: Int = 0
        private set

    /**
     * @param decode pass `index`, its channels offered to the labeller when `feedLabeller`.
     * @param whisper one native pass over `audio`, returning its stitched segments; throws when the pass failed.
     */
    fun run(
        isInterrupted: () -> Boolean,
        decode: (index: Int, feedLabeller: Boolean) -> Slice,
        whisper: (audio: FloatArray, chunk: ChunkPlan.Chunk, index: Int) -> List<TranscriptSegment>,
    ): List<TranscriptSegment> {
        var stored = session?.load(PassCheckpoint.Plan.Seekable(plan), cloud = false).orEmpty()
        val all = mutableListOf<TranscriptSegment>()
        for (index in plan.indices) {
            if (isInterrupted()) break
            var slice: Slice? = decode(index, true)
            if (index < stored.size) {
                if (slice?.startMs == stored[index].actualFromMs) {
                    all += stored[index].segments
                    resumed = index + 1
                    continue
                }
                session?.discard(LibraryLines.PASS_DISCARDED_ACTUAL_START)
                stored = emptyList()
                resumed = 0
                all.clear()
                // One slice on the heap (#63): this one is dropped while the earlier passes are decoded again, then decoded
                // again itself, for whisper only (the labeller already heard it).
                slice = null
                all += redo(index, isInterrupted, decode, whisper)
                if (isInterrupted()) break
                slice = decode(index, false)
            }
            all += pass(requireNotNull(slice), index, isInterrupted, whisper)
        }
        return all
    }

    /** Passes 0 until [until] again, for whisper only, after a doubt. */
    private fun redo(
        until: Int,
        isInterrupted: () -> Boolean,
        decode: (Int, Boolean) -> Slice,
        whisper: (FloatArray, ChunkPlan.Chunk, Int) -> List<TranscriptSegment>,
    ): List<TranscriptSegment> {
        val out = mutableListOf<TranscriptSegment>()
        for (index in 0 until until) {
            if (isInterrupted()) break
            out += pass(decode(index, false), index, isInterrupted, whisper)
        }
        return out
    }

    private fun pass(
        slice: Slice,
        index: Int,
        isInterrupted: () -> Boolean,
        whisper: (FloatArray, ChunkPlan.Chunk, Int) -> List<TranscriptSegment>,
    ): List<TranscriptSegment> {
        val segments = if (slice.audio.isEmpty()) emptyList() else whisper(slice.audio, plan[index].copy(decodeFromMs = slice.startMs), index)
        // Written only when the pass returned AND the token is clear: an aborted pass's partial list is never kept (H3).
        if (!isInterrupted()) session?.write(PassCheckpoint.Pass(index, plan[index].decodeFromMs, slice.startMs, segments))
        return segments
    }
}

/**
 * The sequential walk with resume (G10-C r2): a recording that declares no length is decoded once, front to back, in windows
 * on the ChunkPlan grid ([SequentialWindows]); every window reaches the labeller, a window the checkpoint holds (same index,
 * the same start exactly) is not sent to whisper. A start that differs is a doubt: the checkpoint is discarded and the walk
 * starts again from the front, offering the labeller only the windows it has not heard yet, so nothing is stitched on a doubt
 * and no turn is counted twice. Pure orchestration over [walk]; [TranscriptionEngine] gives it the real decode.
 */
internal class SequentialResume(
    private val session: PassCheckpoint.Session?,
    private val passMs: Long = ChunkPlan.TARGET_CHUNK_MS,
    private val overlapMs: Long = ChunkPlan.OVERLAP_MS,
) {
    class Window(val index: Int, val audio: FloatArray, val chunk: ChunkPlan.Chunk)

    /** How many windows came from the checkpoint; 0 after a doubt or with none. */
    var resumed: Int = 0
        private set

    /**
     * @param walk one front-to-back decode: windows below `labelFrom` are not offered to the labeller; it ends early (the way
     *   a stop does) once `stopWalk` is true; each window goes to `onWindow`.
     * @param whisper one native pass over a window, returning its stitched segments; throws when the pass failed.
     */
    fun run(
        isInterrupted: () -> Boolean,
        walk: (labelFrom: Int, stopWalk: () -> Boolean, onWindow: (Window) -> Unit) -> Unit,
        whisper: (audio: FloatArray, chunk: ChunkPlan.Chunk, index: Int) -> List<TranscriptSegment>,
    ): List<TranscriptSegment> {
        var stored = session?.load(PassCheckpoint.Plan.Sequential(passMs, overlapMs), cloud = false).orEmpty()
        var labelFrom = 0
        while (true) {
            val all = mutableListOf<TranscriptSegment>()
            var doubtAt = -1
            walk(labelFrom, { doubtAt >= 0 }) { window ->
                if (doubtAt >= 0 || isInterrupted()) return@walk
                val kept = stored.getOrNull(window.index)
                if (kept != null) {
                    if (window.chunk.decodeFromMs == kept.actualFromMs) {
                        all += kept.segments
                        resumed = window.index + 1
                    } else {
                        session?.discard(LibraryLines.PASS_DISCARDED_ACTUAL_START)
                        stored = emptyList()
                        resumed = 0
                        doubtAt = window.index
                    }
                    return@walk
                }
                val segments = if (window.audio.isEmpty()) emptyList() else whisper(window.audio, window.chunk, window.index)
                if (!isInterrupted()) {
                    session?.write(
                        PassCheckpoint.Pass(window.index, ChunkPlan.plannedFromMs(window.index, overlapMs, passMs), window.chunk.decodeFromMs, segments),
                    )
                }
                all += segments
            }
            if (doubtAt < 0) return all
            // The labeller heard windows 0..doubtAt in this walk.
            labelFrom = doubtAt + 1
        }
    }
}
