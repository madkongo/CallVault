/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import java.io.InputStream

/** What of a native tombstone [CrashTraceStore] keeps (BabApps item 104 review, privacy). Pure. */
object CrashTraceFilter {

    private val REGISTER_LINE = Regex("""^\s+(x\d+|r\d+|[re]?[abcd]x|sp|lr|pc|ip|fp)\s+[0-9a-fA-F]{6,}""")
    private val FRAME_LINE = Regex("""^\s*#\d+\s+pc\s""")

    /**
     * The header (build, ABI, time, process, signal, abort message) and the backtrace frames. Everything else in a
     * tombstone (registers, memory dumps, open files, log lines, maps) is dropped: those parts can hold file names,
     * numbers and text the person never agreed to send.
     */
    fun headerAndBacktrace(tombstone: String): String {
        val out = StringBuilder()
        var inBacktrace = false
        var headerDone = false
        for (line in tombstone.lineSequence()) {
            val t = line.trim()
            when {
                t.startsWith("backtrace:") -> { headerDone = true; inBacktrace = true; out.append(line).append('\n') }
                inBacktrace && FRAME_LINE.containsMatchIn(line) -> out.append(line).append('\n')
                inBacktrace -> inBacktrace = false
                headerDone -> Unit
                REGISTER_LINE.containsMatchIn(line) || t.startsWith("memory near") || t.startsWith("open files") ||
                    t.startsWith("---") -> headerDone = true
                else -> out.append(line).append('\n')
            }
        }
        return out.toString().trimEnd()
    }

    /** At most [limit] characters of [input]; never reads past them. */
    fun readBounded(input: InputStream, limit: Int): String {
        val reader = input.bufferedReader()
        val buf = CharArray(limit)
        var n = 0
        while (n < limit) {
            val r = reader.read(buf, n, limit - n)
            if (r < 0) break
            n += r
        }
        return String(buf, 0, n)
    }
}
