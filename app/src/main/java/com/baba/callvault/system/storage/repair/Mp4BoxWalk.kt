/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

/**
 * Reads only the top-level boxes of an MP4 to find where a cut-off file's mdat payload lies (G02-E §3b.1). It never reads samples.
 *
 * MediaMuxer's MPEG4Writer writes `ftyp`, a `free` box reserving the moov (its body is the character '0'), then `mdat` with
 * size=1 and the largesize placeholder `????????`, then raw AAC access units. A kill leaves no moov and the size unpatched.
 */
object Mp4BoxWalk {

    /** Reads up to [len] bytes at [pos] into [buf]; the count read (less only at the end). */
    fun interface ReadAt { fun read(pos: Long, buf: ByteArray, len: Int): Int }

    sealed interface Result {
        /** Not ISO-BMFF at offset 0 (no `ftyp`). */
        data object NotMp4 : Result

        /** A complete moov is there: not a cut-off this repair understands (UNKNOWN_DAMAGE when it still does not play). */
        data object HasMoov : Result

        /** Cut off before any audio byte (inside ftyp, free or the mdat header): no audio (D8). */
        data object NoPayload : Result

        /** No mdat found, not even by the signature scan. */
        data object BadContainer : Result

        /** The mdat payload, `[start, end)`; [byScan] when the box walk failed and the signature scan found it. */
        data class CutOff(val payloadStart: Long, val payloadEnd: Long, val byScan: Boolean) : Result {
            val payloadBytes: Long get() = payloadEnd - payloadStart
        }
    }

    const val SCAN_BYTES = 1L shl 20
    private val SKIP = setOf("ftyp", "free", "skip", "wide", "uuid", "udta")
    private val PLACEHOLDER = ByteArray(8) { '?'.code.toByte() }

    fun walk(fileLength: Long, read: ReadAt): Result {
        val h = ByteArray(16)
        if (fileLength < 8) return Result.NotMp4 // the rescue's own empty-file rule handles anything this small
        if (read.read(0, h, 8) < 8 || type(h) != "ftyp") return Result.NotMp4
        var pos = 0L
        var boxes = 0
        while (pos < fileLength) {
            if (boxes++ > MAX_BOXES) return scan(fileLength, read)
            val got = read.read(pos, h, 16)
            if (got < 8) return Result.NoPayload // cut inside a box header before the mdat
            val size32 = u32(h, 0)
            val t = type(h)
            val headerLen: Int
            val size: Long
            when (size32) {
                1L -> {
                    if (got < 16) return Result.NoPayload
                    headerLen = 16
                    // A malformed 64-bit size (negative, or past the file) never moves the position: it reads as "to the end".
                    size = if (h.copyOfRange(8, 16).contentEquals(PLACEHOLDER)) -1L else u64(h, 8).let { if (it < 0 || it > fileLength - pos) -1L else it }
                }
                0L -> { headerLen = 8; size = -1L }
                else -> { headerLen = 8; size = size32 }
            }
            if (t == "mdat") {
                val start = pos + headerLen
                if (start >= fileLength) return Result.NoPayload
                val declaredEnd = if (size > 0) pos + size else -1L
                val end = if (declaredEnd <= 0 || declaredEnd > fileLength) fileLength else declaredEnd
                if (end < fileLength && hasMoovAfter(end, fileLength, read)) return Result.HasMoov
                return Result.CutOff(start, end, byScan = false)
            }
            if (t == "moov") {
                return if (size > 0 && pos + size <= fileLength) Result.HasMoov else Result.BadContainer
            }
            if (t !in SKIP || size in 0 until headerLen) return scan(fileLength, read)
            if (size < 0) return scan(fileLength, read)
            if (pos + size > fileLength) {
                // Cut inside a box before the mdat (MPEG4Writer's free reservation): nothing of the audio was written.
                return if (t == "free" || t == "ftyp" || t == "skip") Result.NoPayload else scan(fileLength, read)
            }
            pos += size
        }
        return Result.NoPayload
    }

    /** The signature scan of the first [SCAN_BYTES]: an `mdat` tag with a header-shaped size before it. */
    private fun scan(fileLength: Long, read: ReadAt): Result {
        val n = minOf(fileLength, SCAN_BYTES).toInt()
        val b = ByteArray(n)
        val got = read.read(0, b, n)
        for (i in 4..got - 4) {
            if (b[i] == 'm'.code.toByte() && b[i + 1] == 'd'.code.toByte() && b[i + 2] == 'a'.code.toByte() && b[i + 3] == 't'.code.toByte()) {
                val size32 = u32(b, i - 4)
                val headerLen = if (size32 == 1L) 16 else 8
                val start = i - 4L + headerLen
                if (size32 == 1L && i + 12 > got) continue
                if (start < fileLength) return Result.CutOff(start, fileLength, byScan = true)
            }
        }
        return Result.BadContainer
    }

    private fun hasMoovAfter(from: Long, fileLength: Long, read: ReadAt): Boolean {
        var pos = from
        val h = ByteArray(8)
        var boxes = 0
        while (pos + 8 <= fileLength && boxes++ < MAX_BOXES) {
            if (read.read(pos, h, 8) < 8) return false
            val size = u32(h, 0)
            if (size < 8) return false
            if (type(h) == "moov") return pos + size <= fileLength
            pos += size
        }
        return false
    }

    private const val MAX_BOXES = 64

    private fun type(h: ByteArray): String = String(h, 4, 4, Charsets.ISO_8859_1)

    private fun u32(b: ByteArray, at: Int): Long =
        ((b[at].toLong() and 0xFF) shl 24) or ((b[at + 1].toLong() and 0xFF) shl 16) or ((b[at + 2].toLong() and 0xFF) shl 8) or (b[at + 3].toLong() and 0xFF)

    private fun u64(b: ByteArray, at: Int): Long = (u32(b, at) shl 32) or u32(b, at + 4)

    /** A [ReadAt] over a whole byte array (tests, small files). */
    fun of(bytes: ByteArray): ReadAt = ReadAt { pos, buf, len ->
        if (pos >= bytes.size) 0 else { val n = minOf(len.toLong(), bytes.size - pos).toInt(); System.arraycopy(bytes, pos.toInt(), buf, 0, n); n }
    }

    /** A [ReadAt] over a file. */
    fun of(raf: java.io.RandomAccessFile): ReadAt = ReadAt { pos, buf, len ->
        raf.seek(pos)
        var total = 0
        while (total < len) { val r = raf.read(buf, total, len - total); if (r < 0) break; total += r }
        total
    }
}
