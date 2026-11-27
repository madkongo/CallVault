/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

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
            val slice = decode(index, true)
            if (index < stored.size) {
                if (slice.startMs == stored[index].actualFromMs) {
                    all += stored[index].segments
                    resumed = index + 1
                    continue
                }
                session?.discard("actual start")
                stored = emptyList()
                resumed = 0
                all.clear()
                all += redo(index, isInterrupted, decode, whisper)
                if (isInterrupted()) break
            }
            all += pass(slice, index, isInterrupted, whisper)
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
