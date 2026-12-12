/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import com.baba.callvault.data.LibraryWords
import com.baba.callvault.transcription.ChunkPlan
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/**
 * Cuts a recording whose length is not known into container pieces, reading its packets once from the start, with no
 * seek (G10 §5.1, #106, N2-125, H8). Android's Opus extractor cannot seek a file that declares no length, so before
 * this such a file went up whole (any size up to 20 MB, one long wait) or as WAV passes (11x the data).
 *
 * The packets are copied, never re-encoded. Piece k keeps `[k × passMs, (k + 1) × passMs)` of sample time and starts
 * with a run-up: the last [overlapMs] of packets before that, buffered and replayed (📐 ≈ 90 KB at 24 kbps). It starts
 * at the packet at or before [ChunkPlan.plannedFromMs], so its real start ([Piece.actualFromMs]) is never later than the
 * planned one and at most one packet earlier.
 *
 * All or nothing: every piece is written before any is sent, and if any piece fails the whole result is [Outcome.Refused]
 * with a reason (no partial upload). The pieces are files the caller deletes; on a refusal or a stop they are already
 * gone. Pure bookkeeping over a [PacketSource] and a [PieceWriter], so the cut is tested on the JVM.
 */
internal object SequentialRemux {

    /** One compressed packet: its time in the recording, its bytes and its muxer flags. */
    class Packet(val timeUs: Long, val bytes: ByteArray, val flags: Int)

    fun interface PacketSource {
        /** The next packet, or null at the end of the recording. */
        fun next(): Packet?
    }

    /** One piece being written. [write] takes the time inside the piece, which starts at 0. */
    interface PieceWriter {
        fun write(packet: Packet, pieceTimeUs: Long)

        /** Closes the piece; its file is complete. */
        fun finish(): File

        /** Drops the piece and its file (on a stop or a failure). Never throws. */
        fun abandon()
    }

    /**
     * One piece on the call's timeline. [plannedFromMs] is [ChunkPlan.plannedFromMs] for [index]; [actualFromMs] is its
     * first packet; [keepFromMs] is where its own (non-run-up) audio begins; [endMs] is where the next piece's own audio
     * begins, or the last packet's time for the last piece.
     */
    data class Piece(
        val index: Int,
        val file: File,
        val plannedFromMs: Long,
        val actualFromMs: Long,
        val keepFromMs: Long,
        val endMs: Long,
    ) {
        val chunk: ChunkPlan.Chunk get() = ChunkPlan.Chunk(decodeFromMs = actualFromMs, keepFromMs = keepFromMs, endMs = endMs)
    }

    sealed interface Outcome {
        data class Pieces(val pieces: List<Piece>) : Outcome

        /** Nothing usable was made; [reason] is ours (a fixed word, or an exception's class and never its message). */
        data class Refused(val reason: Arg) : Outcome {
            companion object {
                fun notOpened(): Refused = Refused(LibraryWords.word(LibraryLines.CLOUD_CUT_REASON_NOT_OPENED))
                fun noAudioTrack(): Refused = Refused(LibraryWords.word(LibraryLines.CLOUD_CUT_REASON_NO_TRACK))
                fun failed(e: Exception): Refused = Refused(Arg.cls(e))
            }
        }

        data object Stopped : Outcome
    }

    private const val US_PER_MS = 1_000L

    fun cut(
        source: PacketSource,
        newPiece: (index: Int) -> PieceWriter,
        stop: () -> Boolean,
        passMs: Long = ChunkPlan.TARGET_CHUNK_MS,
        overlapMs: Long = CloudSeam.CLOUD_OVERLAP_MS,
    ): Outcome {
        val done = mutableListOf<Piece>()
        var open: OpenPiece? = null
        try {
            val recent = ArrayDeque<Packet>()
            val overlapUs = overlapMs * US_PER_MS
            var lastUs = -1L
            while (true) {
                if (stop()) return stopped(open, done)
                val packet = source.next() ?: break
                val current = open
                val piece = when {
                    current == null -> OpenPiece(0, newPiece(0), packet.timeUs, keepFromMs = 0L, plannedFromMs = 0L)
                    packet.timeUs >= current.boundaryUs(passMs) -> {
                        done += current.finish(endMs = (current.index + 1) * passMs)
                        open = null
                        startNext(current.index + 1, recent, packet, newPiece, passMs, overlapMs)
                    }
                    else -> current
                }
                open = piece
                piece.write(packet)
                lastUs = packet.timeUs
                recent.addLast(packet)
                // Keep the run-up: everything within overlapMs of the newest packet, plus the one packet before it.
                while (recent.size >= 2 && recent[1].timeUs <= packet.timeUs - overlapUs) recent.removeFirst()
            }
            open?.let { done += it.finish(endMs = lastUs / US_PER_MS) }
            open = null
            return Outcome.Pieces(done.toList())
        } catch (e: CancellationException) {
            discard(open, done)
            throw e
        } catch (e: Exception) {
            discard(open, done)
            return Outcome.Refused.failed(e)
        }
    }

    /** Piece [index]: the buffered run-up from the packet at or before its planned start, then [packet]. */
    private fun startNext(
        index: Int,
        recent: ArrayDeque<Packet>,
        packet: Packet,
        newPiece: (Int) -> PieceWriter,
        passMs: Long,
        overlapMs: Long,
    ): OpenPiece {
        val plannedMs = ChunkPlan.plannedFromMs(index, overlapMs, passMs)
        val plannedUs = plannedMs * US_PER_MS
        val from = recent.indexOfLast { it.timeUs <= plannedUs }.coerceAtLeast(0)
        val runUp = recent.drop(from)
        val firstUs = runUp.firstOrNull()?.timeUs ?: packet.timeUs
        val next = OpenPiece(index, newPiece(index), firstUs, keepFromMs = index * passMs, plannedFromMs = plannedMs)
        try {
            runUp.forEach(next::write)
        } catch (e: Exception) {
            // Not yet the caller's open piece, so its discard would miss it: release the muxer and the file here.
            next.writer.abandon()
            throw e
        }
        return next
    }

    private fun stopped(open: OpenPiece?, done: List<Piece>): Outcome {
        discard(open, done)
        return Outcome.Stopped
    }

    private fun discard(open: OpenPiece?, done: List<Piece>) {
        open?.writer?.abandon()
        done.forEach { it.file.delete() }
    }

    private class OpenPiece(
        val index: Int,
        val writer: PieceWriter,
        val firstUs: Long,
        val keepFromMs: Long,
        val plannedFromMs: Long,
    ) {
        fun boundaryUs(passMs: Long): Long = (index + 1) * passMs * US_PER_MS

        fun write(packet: Packet) = writer.write(packet, packet.timeUs - firstUs)

        fun finish(endMs: Long): Piece = Piece(
            index = index,
            file = writer.finish(),
            plannedFromMs = plannedFromMs,
            actualFromMs = firstUs / US_PER_MS,
            keepFromMs = keepFromMs,
            endMs = endMs,
        )
    }
}
