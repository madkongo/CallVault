/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.media.journal

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The AAC sample journal (G02-E §2b): `<staged>.cvj` beside an AAC/MP4 staged or waiting recording, so a recording cut off before
 * MediaMuxer wrote its moov can be rebuilt exactly, every sample at its own length.
 *
 * **Layout** (all little-endian):
 *  - the **preamble**, written by the app when it creates the file, before any audio ([preamble]): `"CVJ1"`, u8 version, i32
 *    boot count (`Settings.Global.BOOT_COUNT`, -1 unreadable), i64 `elapsedRealtime` ms at creation;
 *  - the **format block**, written by the encoder's writer once the muxer has started ([JournalSink.format]): u32 rate, u8 channels,
 *    u8 csd length + the csd-0 bytes, u32 nominal frame µs;
 *  - **records**, u16 each: `0..0xFFFD` one sample of that size, written after the muxer accepted it; `0xFFFE` + i64 the ptsUs of the
 *    next sample (only when it is off the running clock by more than a frame); `0xFFFF` + i64 a clock stamp, `elapsedRealtime` ms,
 *    written just before a sample write, at the first one and whenever 1,000 ms have passed since the last.
 *
 * The preamble is the app's (deviation from §2b, reported): the recorder (shell uid) has no context to read the boot count, and the
 * creation time is an earlier, so still safe, start than `startMuxer`.
 */
object AacJournal {

    const val SUFFIX = ".cvj"
    const val VERSION = 1
    const val PREAMBLE_BYTES = 17
    const val ESC_PTS = 0xFFFE
    const val ESC_CLOCK = 0xFFFF
    const val MAX_SAMPLE = 0xFFFD
    private val MAGIC = byteArrayOf('C'.code.toByte(), 'V'.code.toByte(), 'J'.code.toByte(), '1'.code.toByte())

    fun fileFor(recording: java.io.File): java.io.File = java.io.File(recording.parentFile, recording.name + SUFFIX)

    fun preamble(bootCount: Int, createdElapsedMs: Long): ByteArray =
        ByteBuffer.allocate(PREAMBLE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .put(MAGIC).put(VERSION.toByte()).putInt(bootCount).putLong(createdElapsedMs).array()

    fun formatBlock(rate: Int, channels: Int, csd: ByteArray, frameUs: Int): ByteArray {
        require(csd.size <= 255) { "csd too long" }
        return ByteBuffer.allocate(4 + 1 + 1 + csd.size + 4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(rate).put(channels.toByte()).put(csd.size.toByte()).put(csd).putInt(frameUs).array()
    }

    data class Header(
        val bootCount: Int,
        val createdElapsedMs: Long,
        val rate: Int,
        val channels: Int,
        val csd: ByteArray,
        val frameUs: Int,
    ) {
        override fun equals(other: Any?): Boolean = other is Header && bootCount == other.bootCount &&
            createdElapsedMs == other.createdElapsedMs && rate == other.rate && channels == other.channels &&
            csd.contentEquals(other.csd) && frameUs == other.frameUs
        override fun hashCode(): Int = (rate * 31 + channels) * 31 + csd.contentHashCode()
    }

    /** What a journal says about a payload of a given length. */
    class Read(
        /** Null when the preamble or the format block is missing or damaged; then nothing else in the journal is used. */
        val header: Header?,
        /** The boot count and creation time from a readable preamble, even when the format block is missing. */
        val preambleBoot: Int?,
        val preambleElapsedMs: Long?,
        /** Each sample's length and pts, in mdat order: only samples that fit wholly inside the payload. */
        val sizes: IntArray,
        val ptsUs: LongArray,
        val count: Int,
        /** Bytes of the payload under a record that runs past the payload's end: the half-written sample, dropped (r2 N3). */
        val halfWrittenBytes: Long,
        /** Bytes of the payload covered by no record at all, because the journal ended first: the tail (§3b.4). */
        val uncoveredBytes: Long,
        /** The last complete clock stamp anywhere in the journal (a trailing one included, R3-4); null when none. */
        val lastStampMs: Long?,
        val firstStampMs: Long?,
    ) {
        val covered: Long get() { var s = 0L; for (i in 0 until count) s += sizes[i]; return s }
    }

    /**
     * Reads [journal] against an mdat payload of [payloadLength] bytes (§3b.2). An incomplete record at the end (a torn u16, an
     * escape or a stamp cut at any byte) is ignored (L1); a complete stamp as the last record is valid (R3-4).
     */
    fun read(journal: ByteArray, payloadLength: Long): Read {
        val bb = ByteBuffer.wrap(journal).order(ByteOrder.LITTLE_ENDIAN)
        if (journal.size < PREAMBLE_BYTES || !MAGIC.indices.all { journal[it] == MAGIC[it] } || journal[4].toInt() != VERSION) {
            return Read(null, null, null, IntArray(0), LongArray(0), 0, 0L, payloadLength, null, null)
        }
        bb.position(5)
        val boot = bb.int
        val created = bb.long
        val header = runCatching {
            val rate = bb.int
            val ch = bb.get().toInt() and 0xFF
            val csdLen = bb.get().toInt() and 0xFF
            val csd = ByteArray(csdLen).also { bb.get(it) }
            val frameUs = bb.int
            if (rate <= 0 || ch !in 1..8 || frameUs <= 0) null else Header(boot, created, rate, ch, csd, frameUs)
        }.getOrNull() ?: return Read(null, boot, created, IntArray(0), LongArray(0), 0, 0L, payloadLength, null, null)
        var sizes = IntArray(1024)
        var pts = LongArray(1024)
        var n = 0
        var sum = 0L
        var nextPts = 0L
        var halfWritten = 0L
        var cut = false
        var lastStamp: Long? = null
        var firstStamp: Long? = null
        while (bb.remaining() >= 2) {
            val rec = bb.short.toInt() and 0xFFFF
            when (rec) {
                ESC_CLOCK -> {
                    if (bb.remaining() < 8) break
                    val t = bb.long
                    lastStamp = t
                    if (firstStamp == null) firstStamp = t
                }
                ESC_PTS -> {
                    if (bb.remaining() < 8) break
                    val p = bb.long
                    if (!cut) nextPts = p
                }
                else -> {
                    if (cut) continue // samples still in MPEG4Writer's memory at the kill: never in the file
                    if (sum + rec > payloadLength) {
                        halfWritten = payloadLength - sum
                        cut = true
                        continue
                    }
                    if (n == sizes.size) { sizes = sizes.copyOf(n * 2); pts = pts.copyOf(n * 2) }
                    sizes[n] = rec; pts[n] = nextPts; n++
                    sum += rec
                    nextPts += header.frameUs
                }
            }
        }
        val uncovered = if (cut) 0L else payloadLength - sum
        return Read(header, boot, created, sizes, pts, n, halfWritten, uncovered, lastStamp, firstStamp)
    }
}
