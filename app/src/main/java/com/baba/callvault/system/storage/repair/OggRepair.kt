/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.clips.OggEndOfStream
import java.io.File
import java.io.RandomAccessFile

/**
 * Normalises a cut-off Ogg/Opus file (G02-E §3a): keeps the byte prefix of CRC-valid pages up to the last page that ends a packet
 * (granule ≠ -1), and sets end-of-stream on that page. Lossless: every complete packet the raw held is in the output, unchanged.
 *
 * Android's OggWriter writes one page per buffer as two writes (header, then body), so a kill can leave a torn last page, and it never
 * sets EOS. The verify is structural (CRC, EOS); a duration check would only compare the file with itself (granules are packet starts).
 */
object OggRepair {

    sealed interface Plan {
        /** Copy `[0, keepBytes)`, then mark its last page EOS. [audioPages] complete audio pages kept. */
        data class Keep(val keepBytes: Long, val audioPages: Int, val droppedBytes: Long) : Plan
        /** Headers only, or headers and one torn page (≤ 20 ms): no audio (D8). */
        data object NoAudio : Plan
        /** The first two packets are not OpusHead and OpusTags. */
        data object BadHeaders : Plan
        /** Not Ogg at offset 0. */
        data object NotOgg : Plan
        /**
         * E1-5 (data safety): a bad page with MORE than one page after it. Neither "no audio" nor a lossless prefix: the raw is kept
         * (published as it is if it plays, otherwise FAILED), never deleted.
         */
        data object Damaged : Plan
    }

    private const val HEADER = 27
    private const val MAX_PAGE = HEADER + 255 + 255 * 255

    /** Walks the pages of [read] (length [length]). */
    fun plan(length: Long, read: Mp4BoxWalk.ReadAt): Plan {
        val page = ByteArray(MAX_PAGE)
        var pos = 0L
        var index = 0
        var headersEnd = -1 // the index of the page on which OpusTags completes
        var lastGood = -1L
        var audioPages = 0
        while (pos < length) {
            val got = read.read(pos, page, minOf(MAX_PAGE.toLong(), length - pos).toInt())
            val size = validPageSize(page, got) ?: break
            val bodyAt = HEADER + (page[26].toInt() and 0xFF)
            val granule = le64(page, 6)
            when {
                index == 0 -> if (!startsWith(page, bodyAt, "OpusHead") || (page[5].toInt() and 0x02) == 0) return Plan.BadHeaders
                index == 1 -> {
                    if (!startsWith(page, bodyAt, "OpusTags")) return Plan.BadHeaders
                    if (endsAPacket(page)) headersEnd = 1
                }
                headersEnd < 0 -> if (endsAPacket(page)) headersEnd = index
                granule != -1L -> { lastGood = pos + size; audioPages++ }
            }
            pos += size
            index++
        }
        if (index == 0) return if (length >= 4 && read.read(0, page, 4) == 4 && startsWith(page, 0, "OggS")) Plan.BadHeaders else Plan.NotOgg
        if (index < 2) return Plan.BadHeaders
        // E1-5: what follows the last good page may be at most the one page a kill tore. More pages after it means damage inside
        // the stream: never "no audio" (that deletes) and never a lossless prefix (that would drop audio and delete the raw).
        val after = if (lastGood >= 0) lastGood else pos
        if (capturesFrom(read, after, length, stopAt = 2) > 1) return Plan.Damaged
        if (lastGood < 0) return Plan.NoAudio
        return Plan.Keep(lastGood, audioPages, length - lastGood)
    }

    /** How many `OggS` capture patterns start in `[from, length)`, counting at most [stopAt]. Read in 64 KiB windows. */
    private fun capturesFrom(read: Mp4BoxWalk.ReadAt, from: Long, length: Long, stopAt: Int): Int {
        val buf = ByteArray(64 * 1024 + 3)
        var at = from
        var found = 0
        while (at < length) {
            val n = read.read(at, buf, minOf(buf.size.toLong(), length - at).toInt())
            if (n < 4) break
            for (i in 0..n - 4) if (startsWith(buf, i, "OggS")) { found++; if (found >= stopAt) return found }
            at += n - 3 // overlap three bytes so a pattern across windows is seen once
            if (n < buf.size) break
        }
        return found
    }

    /** Copies the kept prefix of [raw] into [out] and marks its last page EOS. False when that page could not be marked. */
    fun write(raw: File, out: File, keep: Plan.Keep): Boolean {
        raw.inputStream().use { input ->
            out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                var left = keep.keepBytes
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) return false
                    o.write(buf, 0, n)
                    left -= n
                }
            }
        }
        return out.length() == keep.keepBytes && OggEndOfStream.mark(out)
    }

    /** The structural verify (§3a.6): every page CRC-valid to the exact end, and EOS on the last page only. */
    fun verify(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val read = Mp4BoxWalk.of(raf)
            val len = raf.length()
            val page = ByteArray(MAX_PAGE)
            var pos = 0L
            var lastEos = false
            var pages = 0
            while (pos < len) {
                val got = read.read(pos, page, minOf(MAX_PAGE.toLong(), len - pos).toInt())
                val size = validPageSize(page, got) ?: return@use false
                if (lastEos) return@use false // EOS before the last page
                lastEos = (page[5].toInt() and 0x04) != 0
                pos += size
                pages++
            }
            pages >= 3 && lastEos && pos == len
        }
    }.getOrDefault(false)

    /** The page's size when [page] (first [got] bytes) starts with a complete, CRC-valid page; null otherwise. */
    private fun validPageSize(page: ByteArray, got: Int): Int? {
        if (got < HEADER || !startsWith(page, 0, "OggS") || page[4].toInt() != 0) return null
        val segs = page[26].toInt() and 0xFF
        if (got < HEADER + segs) return null
        var body = 0
        for (i in 0 until segs) body += page[HEADER + i].toInt() and 0xFF
        val size = HEADER + segs + body
        if (got < size) return null
        val stored = le32(page, 22)
        val copy = page.copyOf(size)
        for (i in 22..25) copy[i] = 0
        return if (OggEndOfStream.crc(copy) == stored) size else null
    }

    private fun endsAPacket(page: ByteArray): Boolean {
        val segs = page[26].toInt() and 0xFF
        return segs > 0 && (page[HEADER + segs - 1].toInt() and 0xFF) < 255
    }

    private fun startsWith(b: ByteArray, at: Int, s: String): Boolean =
        at + s.length <= b.size && s.indices.all { b[at + it] == s[it].code.toByte() }

    private fun le32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun le64(b: ByteArray, at: Int): Long =
        (le32(b, at).toLong() and 0xFFFFFFFFL) or (le32(b, at + 4).toLong() shl 32)
}
