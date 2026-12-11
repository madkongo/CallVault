/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.io.InputStream

/**
 * Reads a shell stream into at most [maxBytes] bytes (BabApps #496 round 3 M3). One byte past the cap is read to know the text was cut short;
 * a cut-short read is [DumpResult.truncated] and counts as unreadable, never as "no entry". The stream is always closed. A failing read throws,
 * and the reader (which never says the message) classifies it.
 */
internal class StreamDumpSource(private val open: () -> InputStream?) : DumpSource {
    override fun read(maxBytes: Int): DumpResult? {
        val stream = open() ?: return null
        stream.use { input ->
            val out = java.io.ByteArrayOutputStream(minOf(maxBytes, CHUNK))
            val buf = ByteArray(CHUNK)
            var truncated = false
            var n = input.read(buf)
            while (n >= 0 && !truncated) {
                val room = maxBytes - out.size()
                if (n > room) {
                    out.write(buf, 0, room)
                    truncated = true
                } else {
                    out.write(buf, 0, n)
                    n = input.read(buf)
                }
            }
            return DumpResult(out.toByteArray(), truncated)
        }
    }

    private companion object {
        const val CHUNK = 4_096
    }
}
