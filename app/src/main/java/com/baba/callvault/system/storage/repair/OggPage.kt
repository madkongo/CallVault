/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.clips.OggEndOfStream

/** One page of an Ogg file as bytes, shared by [OggRepair] and the corrected start of an app call (`OggSwap`, BabApps #698). */
internal object OggPage {

    const val HEADER = 27
    const val MAX_SIZE = HEADER + 255 + 255 * 255

    /** Where the fields of a page's header start. */
    const val FLAGS_AT = 5
    const val GRANULE_AT = 6
    const val SERIAL_AT = 14
    const val SEQUENCE_AT = 18
    const val CRC_AT = 22
    const val SEGMENTS_AT = 26

    const val FIRST_FLAG = 0x02
    const val LAST_FLAG = 0x04

    /** The whole page at [pos], in an array of exactly its size; null when no complete, CRC-valid page starts there. */
    fun read(read: Mp4BoxWalk.ReadAt, pos: Long): ByteArray? {
        val start = ByteArray(HEADER + 255)
        val got = read.read(pos, start, start.size)
        val size = declaredSize(start, got) ?: return null
        val page = if (size <= got) start.copyOf(size) else ByteArray(size)
        val held = if (size <= got) size else read.read(pos, page, size)
        return page.takeIf { validSize(it, held) == size }
    }

    /** The page's size when [page] (first [got] bytes) starts with a complete, CRC-valid page; null otherwise. */
    fun validSize(page: ByteArray, got: Int): Int? {
        val size = declaredSize(page, got) ?: return null
        if (got < size) return null
        val stored = le32(page, CRC_AT)
        val copy = page.copyOf(size)
        for (i in CRC_AT until SEGMENTS_AT) copy[i] = 0
        return if (OggEndOfStream.crc(copy) == stored) size else null
    }

    /** The size a page's header gives it; null when the first [got] bytes of [page] hold no whole header. */
    private fun declaredSize(page: ByteArray, got: Int): Int? {
        if (got < HEADER || !startsWith(page, 0, "OggS") || page[4].toInt() != 0) return null
        if (got < bodyAt(page)) return null
        return bodyAt(page) + (HEADER until bodyAt(page)).sumOf { page[it].toInt() and 0xFF }
    }

    fun bodyAt(page: ByteArray): Int = HEADER + (page[SEGMENTS_AT].toInt() and 0xFF)

    fun endsAPacket(page: ByteArray): Boolean {
        val end = bodyAt(page)
        return end > HEADER && (page[end - 1].toInt() and 0xFF) < 255
    }

    /** How many packets end on [page]. */
    fun packetEnds(page: ByteArray): Int = (HEADER until bodyAt(page)).count { (page[it].toInt() and 0xFF) < 255 }

    fun startsWith(b: ByteArray, at: Int, s: String): Boolean =
        at + s.length <= b.size && s.indices.all { b[at + it] == s[it].code.toByte() }

    fun le32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    fun le64(b: ByteArray, at: Int): Long =
        (le32(b, at).toLong() and 0xFFFFFFFFL) or (le32(b, at + 4).toLong() shl 32)
}
