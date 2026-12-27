/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import com.baba.callvault.data.clips.OggEndOfStream
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Refusal
import com.baba.callvault.system.storage.repair.Mp4BoxWalk
import com.baba.callvault.system.storage.repair.OggPage
import com.baba.callvault.utils.safelog.LogKeyed
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * [FrameSwap] for an Opus recording as Android's own writer makes it, one packet to a page: only the swapped pages are made
 * anew, and all the rest of the file is copied as bytes (BabApps #698, design D28 and D29). A muxer would take every frame of
 * the call one by one, which costs too long on a long call.
 *
 * A file built in any other way is a [Doubt], never a guess: the caller then copies it frame by frame.
 */
internal object OggSwap {

    /** What about a file is not as this copy knows it. */
    enum class Doubt(override val logKey: String) : LogKeyed {
        /** It does not begin with OpusHead and OpusTags on pages of their own. */
        HEADERS("headers"),
        /** A page is cut off, or its CRC is wrong. */
        PAGE("page"),
        /** Another serial, a gap in the sequence numbers, or a first or last page in the middle. */
        STREAM("stream"),
        /** An audio page that does not hold exactly one whole packet. */
        PACKETS("packets"),
        /** Audio pages that are not one frame apart, so page `j` need not be frame `j`. */
        TIMES("times"),
        /** The numbers of pages and frames do not fit together. */
        COUNT("count"),
    }

    private class Unlike(val doubt: Doubt) : Exception()

    /**
     * Writes [fixed]: [original] with the packets of its first [swapFrames] audio pages taken from [opening], in which
     * [openingFrames] frames were counted by other means. Null = done; a [Doubt] = [fixed] is not to be used.
     */
    fun write(original: File, opening: File, openingFrames: Int, swapFrames: Int, fixed: File, goOn: () -> Unit): Doubt? = try {
        RandomAccessFile(original, "r").use { old ->
            RandomAccessFile(opening, "r").use { new ->
                fixed.outputStream().buffered(PIECE_BYTES).use { out -> write(old, new, openingFrames, swapFrames, out, goOn) }
            }
        }
        null
    } catch (unlike: Unlike) {
        unlike.doubt
    }

    private fun write(old: RandomAccessFile, new: RandomAccessFile, openingFrames: Int, swapFrames: Int, out: OutputStream, goOn: () -> Unit) {
        val from = Pages(old)
        val opening = Pages(new)
        from.passHeaders()
        opening.passHeaders()
        copy(old, 0, from.at, out, goOn)
        for (index in 0 until swapFrames) {
            if (index % ASK_EVERY_PAGES == 0) goOn()
            out.write(withPacketOf(from.nextAudio(), opening.nextAudio()))
        }
        repeat(openingFrames - swapFrames) { opening.nextAudio() }
        // Only a swap of every frame ends both files; an opening that heard no more than the swap has nothing to join on.
        if (!opening.isAtEnd || from.isAtEnd != (openingFrames == swapFrames)) throw Unlike(Doubt.COUNT)
        val rest = from.at
        if (!from.isAtEnd) from.nextAudio()
        copy(old, rest, from.length, out, goOn)
    }

    /** [page] with the packet of [other]: its version, flags, granule, serial and sequence number stay. */
    private fun withPacketOf(page: ByteArray, other: ByteArray): ByteArray =
        (page.copyOf(OggPage.SEGMENTS_AT) + other.copyOfRange(OggPage.SEGMENTS_AT, other.size)).also(OggEndOfStream::seal)

    private fun copy(file: RandomAccessFile, from: Long, to: Long, out: OutputStream, goOn: () -> Unit) {
        val piece = ByteArray(PIECE_BYTES)
        forPieces(from, to, goOn) { at, size ->
            file.seek(at)
            file.readFully(piece, 0, size)
            out.write(piece, 0, size)
        }
    }

    /**
     * Is [fixed], made by [write], what it was meant to be? The same header pages; every swapped page read back whole, with one
     * packet and all that the original's page says of itself; and after them the original's own bytes to the end. Null = yes.
     */
    fun check(original: File, fixed: File, swapFrames: Int, goOn: () -> Unit): Refusal? = try {
        RandomAccessFile(original, "r").use { old -> RandomAccessFile(fixed, "r").use { new -> check(old, new, swapFrames, goOn) } }
    } catch (_: Unlike) {
        Refusal.PAGE
    }

    private fun check(old: RandomAccessFile, new: RandomAccessFile, swapFrames: Int, goOn: () -> Unit): Refusal? {
        val was = Pages(old)
        val now = Pages(new)
        was.passHeaders()
        now.passHeaders()
        if (was.at != now.at || !sameBytes(old, 0, new, 0, was.at, goOn)) return Refusal.CODEC_DATA
        for (index in 0 until swapFrames) {
            if (index % ASK_EVERY_PAGES == 0) goOn()
            val page = was.nextAudio()
            val swapped = now.nextAudio()
            if ((0 until OggPage.CRC_AT).any { page[it] != swapped[it] }) return Refusal.PAGE
        }
        val left = was.length - was.at
        return when {
            now.length - now.at != left -> Refusal.FRAME_COUNT
            !sameBytes(old, was.at, new, now.at, left, goOn) -> Refusal.FRAME_BYTES
            else -> null
        }
    }

    private fun sameBytes(a: RandomAccessFile, fromA: Long, b: RandomAccessFile, fromB: Long, count: Long, goOn: () -> Unit): Boolean {
        val pieceA = ByteArray(PIECE_BYTES)
        val pieceB = ByteArray(PIECE_BYTES)
        forPieces(0, count, goOn) { at, size ->
            a.seek(fromA + at)
            a.readFully(pieceA, 0, size)
            b.seek(fromB + at)
            b.readFully(pieceB, 0, size)
            // What is left in both beyond a shorter last piece is the piece before, found equal already.
            if (!pieceA.contentEquals(pieceB)) return false
        }
        return true
    }

    private inline fun forPieces(from: Long, to: Long, goOn: () -> Unit, piece: (at: Long, size: Int) -> Unit) {
        var at = from
        while (at < to) {
            goOn()
            val size = minOf(PIECE_BYTES.toLong(), to - at).toInt()
            piece(at, size)
            at += size
        }
    }

    /** Reads [file] page by page from its start, and throws [Unlike] at the first page that is not as it should be. */
    private class Pages(file: RandomAccessFile) {
        val length = file.length()
        var at = 0L
            private set
        val isAtEnd: Boolean get() = at == length

        private val read = Mp4BoxWalk.of(file)
        private var last: ByteArray? = null
        private var lastGranule: Long? = null

        /** Goes to the first audio page: the one after the page on which the OpusTags packet ends, however long that is. */
        fun passHeaders() {
            val head = next()
            if (flags(head) != OggPage.FIRST_FLAG || !holds(head, "OpusHead") || !isOnePacket(head)) throw Unlike(Doubt.HEADERS)
            var tags = next()
            if (!holds(tags, "OpusTags")) throw Unlike(Doubt.HEADERS)
            while (OggPage.packetEnds(tags) == 0) tags = next()
            if (!isOnePacket(tags)) throw Unlike(Doubt.HEADERS)
        }

        fun nextAudio(): ByteArray {
            val page = next()
            val flags = flags(page)
            if (!isOnePacket(page) || page.size == OggPage.bodyAt(page) || flags and CONTINUED_FLAG != 0) throw Unlike(Doubt.PACKETS)
            if (flags != 0 && !(flags == OggPage.LAST_FLAG && isAtEnd)) throw Unlike(Doubt.STREAM)
            val granule = OggPage.le64(page, OggPage.GRANULE_AT)
            val isInStep = lastGranule?.let { granule == it + FrameSwapRules.Codec.OPUS.frameSamples } ?: (granule >= 0)
            if (!isInStep) throw Unlike(Doubt.TIMES)
            lastGranule = granule
            return page
        }

        private fun next(): ByteArray {
            if (isAtEnd) throw Unlike(Doubt.COUNT)
            val page = OggPage.read(read, at) ?: throw Unlike(Doubt.PAGE)
            last?.let {
                val isSameStream = OggPage.le32(page, OggPage.SERIAL_AT) == OggPage.le32(it, OggPage.SERIAL_AT)
                val isNext = OggPage.le32(page, OggPage.SEQUENCE_AT) == OggPage.le32(it, OggPage.SEQUENCE_AT) + 1
                if (!isSameStream || !isNext) throw Unlike(Doubt.STREAM)
            }
            last = page
            at += page.size
            return page
        }

        private fun flags(page: ByteArray): Int = page[OggPage.FLAGS_AT].toInt() and 0xFF
        private fun holds(page: ByteArray, name: String): Boolean = OggPage.startsWith(page, OggPage.bodyAt(page), name)
        private fun isOnePacket(page: ByteArray): Boolean = OggPage.packetEnds(page) == 1 && OggPage.endsAPacket(page)
    }

    private const val CONTINUED_FLAG = 0x01

    /** About 10 s of sound. */
    private const val ASK_EVERY_PAGES = 500

    /** More than a minute of sound at the usual bit rates. */
    private const val PIECE_BYTES = 256 * 1024
}
