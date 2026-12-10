/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

/**
 * The watch's always-on lines (design §5.11): a ring of the last [CAP] lines, served as dump key `call_watch_log`, because the recorder's
 * AppLogger is debug-only. Lines carry closed words and counts only: a caller must never pass a number or a name (the core never has a
 * number; a push only says whether one came).
 */
class CallWatchLog(private val clockWall: () -> Long = System::currentTimeMillis, private val echo: (String) -> Unit = {}) {
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun add(line: String) {
        val clean = line.replace('\n', ' ').take(MAX_LINE)
        val stamped = "${clockWall()} $clean"
        lines.addLast(stamped)
        while (lines.size > CAP) lines.removeFirst()
        runCatching { echo(clean) }
    }

    @Synchronized
    fun snapshot(): List<String> = lines.toList()

    companion object {
        const val CAP = 50
        private const val MAX_LINE = 240
    }
}
