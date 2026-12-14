/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.encoder.EncoderPump

/**
 * The encoder side of BabApps #571: time the capture lost is written to the file as silence of the same length, so the file stays on the
 * call's clock (transcript times, and the mute and hold spans the app maps by wall-clock offset).
 *
 * Two kinds of owed silence, paid in this order before the next real chunk (the order they happened in):
 * - **seen**: a real chunk the codec refused ([chunkFed] with `DROPPED`). The level meter and the speaker detector already saw its audio, so
 *   they are not told again.
 * - **unseen**: frames the reader never delivered (a full queue, a dead record, the composite's gaps; [oweUnseen]). Nobody has seen them, so
 *   [onSilence] tells the meter (a GAP window, never an "exact zeros" run) and the speaker detector, per piece fed.
 *
 * `owed` is a plain counter with no per-call cap: only backlog drops make owed silence, and they make exactly as much as the audio lost.
 * [pay] is one pass per real chunk and never spins: after the pump exhausts its retries, splice the remainder here and count the refusal ([zeroPiecesDropped]). A wedged
 * codec stops the filling, and everything still owed is [splicedFrames]. After the stop, [expired] says the wall-clock budget is gone and what is
 * still owed is spliced and counted, never fed.
 *
 * Invariant (📐): frames on the file = frames read + frames lost - [splicedFrames] - [owedFrames] still unpaid.
 */
internal class GapFill(
    private val encodeBytesPerFrame: Int,
    /** Feeds [len] bytes of zeros at [ptsUs]; the pump's answer. */
    private val feed: (zeros: ByteArray, len: Int, ptsUs: Long) -> EncoderPump.Feed,
    /** [frames] frames of silence nobody had seen were just fed: tell the meter and the speaker detector. */
    private val onSilence: (frames: Int) -> Unit,
    private val expired: () -> Boolean,
    private val rate: Int = DirectCaptureConfig.SAMPLE_RATE,
    /** Owed silence nobody had seen was given up on (a wedged codec, the budget gone): it is call time missing from the file (design D14). */
    private val onSpliced: (unseenFrames: Long) -> Unit = {},
) {
    private val zeros = ByteArray(PIECE_FRAMES * encodeBytesPerFrame)
    private var owedSeen = 0L
    private var owedUnseen = 0L

    /** Frames of the file so far: the PTS base. Moves only for a piece or chunk the codec took. */
    var totalFrames = 0L
        private set

    val owedFrames: Long get() = owedSeen + owedUnseen
    var filledUnseenFrames = 0L
        private set
    var filledDroppedFrames = 0L
        private set
    var zeroPiecesDropped = 0L
        private set
    var splicedFrames = 0L
        private set
    var wedged = false
        private set

    class Span(val startMs: Long, val lengthMs: Long)

    private val spanStarts = ArrayList<Long>()
    private val spanLengths = ArrayList<Long>()

    /** The runs of silence on the file, in its own clock; runs that touch are one. */
    fun spans(): List<Span> = spanStarts.indices.map { i -> Span(spanStarts[i] * 1000L / rate, spanLengths[i] * 1000L / rate) }

    fun oweUnseen(frames: Long) { if (frames > 0L) owedUnseen += frames }

    /** A real chunk of [frames] frames went to the pump with this answer. */
    fun chunkFed(fed: EncoderPump.Feed, frames: Int) {
        when (fed) {
            EncoderPump.Feed.QUEUED, EncoderPump.Feed.RECOVERED -> totalFrames += frames
            EncoderPump.Feed.DROPPED -> owedSeen += frames
            EncoderPump.Feed.WEDGED -> { wedged = true; splicedFrames += frames }
        }
    }

    /** The pts of the next piece of the file, in microseconds. */
    fun nextPtsUs(): Long = totalFrames * 1_000_000L / rate

    /** One pass: feeds what is owed, seen first. Ends at the first refused piece, at a wedged codec, or when the budget is gone. */
    fun pay() {
        while (owedFrames > 0L) {
            if (wedged || expired()) { splice(); return }
            val seen = owedSeen > 0L
            val n = minOf(if (seen) owedSeen else owedUnseen, PIECE_FRAMES.toLong()).toInt()
            when (feed(zeros, n * encodeBytesPerFrame, nextPtsUs())) {
                EncoderPump.Feed.QUEUED, EncoderPump.Feed.RECOVERED -> {
                    noteSpan(n)
                    totalFrames += n
                    if (seen) { owedSeen -= n; filledDroppedFrames += n } else { owedUnseen -= n; filledUnseenFrames += n; onSilence(n) }
                }
                EncoderPump.Feed.DROPPED -> { zeroPiecesDropped++; splice(); return }
                EncoderPump.Feed.WEDGED -> { wedged = true; splice(); return }
            }
        }
    }

    private fun splice() {
        val unseen = owedUnseen
        splicedFrames += owedFrames
        owedSeen = 0L
        owedUnseen = 0L
        if (unseen > 0L) onSpliced(unseen)
    }

    private fun noteSpan(frames: Int) {
        val last = spanStarts.size - 1
        if (last >= 0 && spanStarts[last] + spanLengths[last] == totalFrames) { spanLengths[last] += frames; return }
        spanStarts += totalFrames
        spanLengths += frames.toLong()
    }

    companion object {
        /** The most frames fed as one zero piece. */
        const val PIECE_FRAMES = 1_024
    }
}
