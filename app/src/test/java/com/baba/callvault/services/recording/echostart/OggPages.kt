/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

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
}
