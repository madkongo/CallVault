/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import com.baba.callvault.data.clips.OggEndOfStream
import java.io.ByteArrayOutputStream

/** A small Ogg file in memory: two header pages and one page per audio packet, as Android's writer makes them. */
internal object OggPages {

    fun file(granules: List<Long>, tagsBytes: Int = 300): ByteArray = ByteArrayOutputStream().apply {
        write(page(0, ByteArray(19)))
        write(page(0, ByteArray(tagsBytes)))
        granules.forEach { write(page(it, ByteArray(60))) }
    }.toByteArray()

    private fun page(granule: Long, body: ByteArray): ByteArray {
        val segments = List(body.size / 255) { 255 } + body.size % 255
        val head = ByteArray(27)
        "OggS".toByteArray().copyInto(head)
        for (i in 0 until 8) head[6 + i] = (granule shr (8 * i)).toByte()
        head[26] = segments.size.toByte()
        return head + segments.map { it.toByte() }.toByteArray() + body
    }

    /** One page of a [recording]; what a test wants otherwise is changed with `copy`. */
    data class Page(
        val granule: Long, val sequence: Int, val body: ByteArray, val segments: List<Int> = List(body.size / 255) { 255 } + body.size % 255,
        val flags: Int = 0, val serial: Int = 0x1234,
    ) {
        fun bytes(): ByteArray {
            val head = ByteArray(27)
            "OggS".toByteArray().copyInto(head)
            head[5] = flags.toByte()
            for (i in 0 until 8) head[6 + i] = (granule shr (8 * i)).toByte()
            for (i in 0 until 4) { head[14 + i] = (serial shr (8 * i)).toByte(); head[18 + i] = (sequence shr (8 * i)).toByte() }
            head[26] = segments.size.toByte()
            return (head + segments.map { it.toByte() }.toByteArray() + body).also(OggEndOfStream::seal)
        }
    }

    /**
     * An Opus recording page by page as Android's writer makes it: the headers, then one page for each of [packets], 960 samples
     * apart from [firstGranule] on. [tags] is the OpusTags packet cut into pages; all but the last must be whole segments.
     */
    fun recording(packets: List<ByteArray>, serial: Int = 0x1234, firstGranule: Long = 0, tags: List<ByteArray> = listOf(TAGS)): List<Page> {
        val head = Page(0, 0, "OpusHead".toByteArray() + ByteArray(11), flags = 2, serial = serial)
        val tagPages = tags.mapIndexed { i, part ->
            val segments = if (i == tags.lastIndex) List(part.size / 255) { 255 } + part.size % 255 else List(part.size / 255) { 255 }
            Page(0, 1 + i, part, segments, flags = if (i == 0) 0 else 1, serial = serial)
        }
        return listOf(head) + tagPages + packets.mapIndexed { i, packet -> Page(firstGranule + i * 960L, 1 + tags.size + i, packet, serial = serial) }
    }

    fun bytes(pages: List<Page>): ByteArray = ByteArrayOutputStream().apply { pages.forEach { write(it.bytes()) } }.toByteArray()

    val TAGS = "OpusTags".toByteArray() + ByteArray(15)
}
