/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import com.baba.callvault.server.encoder.EncoderPump

/**
 * A copy of the first minute of an app call's file, both sides apart, kept in the recorder's memory while the call runs
 * (BabApps #698, design D1 to D7). The file itself is recorded exactly as without it. When the delay of a late far voice is
 * found, the copy lets the stretch before that moment be mixed again as if the delay had been known from the start.
 *
 * [fed] runs on the capture thread, which is the only writer, and never throws: any failure switches the copy off for this call.
 */
internal class OpeningWindow(
    roomBytes: Long = heapRoom(),
    private val newBlock: (Int) -> ByteArray = ::ByteArray,
) {
    /** What the call's end left: nothing to correct, a reason there is no copy, a delay found too late, or an [Opening]. */
    sealed interface End {
        object None : End
        class Off(val reason: OpeningLine.Off) : End
        class Late(val delayFrames: Int, val atFrames: Long) : End
        class Ready(val opening: Opening) : End
    }

    private var off: OpeningLine.Off? = if (roomBytes < MIN_ROOM_BYTES) OpeningLine.Off.MEMORY else null
    private val blocks = ArrayList<ByteArray>()

    /** Frames kept, and frames the file has: the same until the copy stops. */
    private var kept = 0
    private var fileFrames = 0L

    /** The first file frame mixed with a delay, and that delay; -1 and 0 while there is none. */
    private var changeAt = -1L
    private var changeDelay = 0

    /** One 20 ms chunk of the file: [near], and [farMixed] as it was mixed with [liveDelay]. [answer] is what the encoder said to it. */
    fun fed(answer: EncoderPump.Feed, near: ByteArray, farMixed: ByteArray, liveDelay: Int) {
        if (off != null) return
        if (answer != EncoderPump.Feed.QUEUED && answer != EncoderPump.Feed.RECOVERED) return switchOff(OpeningLine.Off.CHUNK)
        try {
            if (changeAt < 0 && liveDelay > 0) { changeAt = fileFrames; changeDelay = liveDelay }
            if (kept.toLong() == fileFrames && kept < limit()) copy(near, farMixed)
            fileFrames += Opening.CHUNK_FRAMES
        } catch (_: OutOfMemoryError) {
            switchOff(OpeningLine.Off.MEMORY)
        } catch (_: Throwable) {
            switchOff(OpeningLine.Off.COPY)
        }
    }

    private fun limit(): Long = if (changeAt < 0) MAX_FRAMES else minOf(MAX_FRAMES, changeAt + AFTER_CHANGE_FRAMES)

    private fun copy(near: ByteArray, far: ByteArray) {
        val at = kept % Opening.BLOCK_FRAMES * 2
        if (at == 0) blocks.add(newBlock(Opening.BLOCK_BYTES))
        val block = blocks.last()
        System.arraycopy(near, 0, block, at, Opening.CHUNK_FRAMES * 2)
        System.arraycopy(far, 0, block, Opening.FAR_AT + at, Opening.CHUNK_FRAMES * 2)
        kept += Opening.CHUNK_FRAMES
    }

    private fun switchOff(reason: OpeningLine.Off) {
        off = reason
        blocks.clear()
    }

    /**
     * The loop is over. [settledDelay] is asked once, and only when no delay went live: one that was found but not yet used,
     * or null when the line-up failed and nobody knows.
     */
    fun end(frameSamples: Int, settledDelay: () -> Int?): End {
        off?.let { return End.Off(it) }
        val delay = if (changeDelay > 0) changeDelay else settledDelay() ?: return End.Off(OpeningLine.Off.LINE_UP)
        if (delay <= 0) return End.None
        val change = if (changeAt >= 0) changeAt else Long.MAX_VALUE
        val isWholeFile = kept.toLong() == fileFrames
        return when {
            change != Long.MAX_VALUE && kept - change >= MIN_AFTER_CHANGE_FRAMES -> {
                val swapFrames = ((change + SWAP_AFTER_CHANGE_FRAMES + frameSamples - 1) / frameSamples).toInt()
                End.Ready(Opening(OpeningLine.Rule.A, delay, change, kept, swapFrames, blocks.toList()))
            }
            isWholeFile -> {
                val swapFrames = (kept + frameSamples - 1) / frameSamples
                End.Ready(Opening(OpeningLine.Rule.B, delay, change, kept, swapFrames, blocks.toList()))
            }
            else -> End.Late(delay, if (changeAt >= 0) changeAt else fileFrames)
        }
    }

    companion object {
        const val MAX_FRAMES = 60L * EchoAligner.SAMPLE_RATE
        private const val AFTER_CHANGE_FRAMES = 5L * EchoAligner.SAMPLE_RATE

        /** The swap ends 300 ms after the change; the copy must reach at least 500 ms past it, so the new encode does too. */
        private const val SWAP_AFTER_CHANGE_FRAMES = EchoAligner.SAMPLE_RATE * 3 / 10
        private const val MIN_AFTER_CHANGE_FRAMES = EchoAligner.SAMPLE_RATE / 2

        /** No copy is started with less free heap than this (the copy needs 11.5 MB at most). */
        const val MIN_ROOM_BYTES = 48L * 1024 * 1024

        private fun heapRoom(): Long = Runtime.getRuntime().run { maxMemory() - (totalMemory() - freeMemory()) }
    }
}
