/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import java.io.File
import java.io.FileOutputStream

/**
 * The clock-change log (G02-E §3c.3, R3-1): `filesDir/repair/clock_changes.log`, one line `elapsedMs wallMs bootCount` per
 * `ACTION_TIME_CHANGED`. Its only writer is [TimeChangedReceiver], with one `O_APPEND` write per line; it never touches a note, so
 * notes stay single-writer under the repair's per-file lock. The repair only reads it; the repair worker rotates it.
 */
object ClockChangeLog {
    const val DIR = "repair"
    const val NAME = "clock_changes.log"
    const val OLD = "clock_changes.log.old"
    /** Left by the receiver when an append failed: from then on the log cannot rule a change out. */
    const val UNKNOWN = "clock_changes.unknown"
    const val ROTATE_BYTES = 64L * 1024

    data class Line(val elapsedMs: Long, val wallMs: Long, val bootCount: Int)

    /** The receiver's write: one line, one write(2) with O_APPEND. Throws on failure (the receiver logs it). */
    fun append(dir: File, line: Line) {
        dir.mkdirs()
        FileOutputStream(File(dir, NAME), true).use { it.write("${line.elapsedMs} ${line.wallMs} ${line.bootCount}\n".toByteArray()) }
    }

    /**
     * Every line of both files, or null when either exists and cannot be read, or holds a line that does not parse (a torn or
     * foreign line: unknown, so a change is possible). Missing files are no lines.
     */
    fun read(dir: File): List<Line>? {
        if (File(dir, UNKNOWN).exists()) return null
        val out = ArrayList<Line>()
        for (name in listOf(OLD, NAME)) {
            val f = File(dir, name)
            if (!f.exists()) continue
            val text = runCatching { f.readText() }.getOrNull() ?: return null
            for (raw in text.split('\n')) {
                if (raw.isEmpty()) continue
                val p = raw.split(' ')
                val line = if (p.size == 3) {
                    val e = p[0].toLongOrNull(); val w = p[1].toLongOrNull(); val b = p[2].toIntOrNull()
                    if (e != null && w != null && b != null) Line(e, w, b) else null
                } else null
                out += line ?: return null
            }
        }
        return out
    }

    /** Renames the log to [OLD] once it passes [ROTATE_BYTES], deleting the previous [OLD] first. Only the repair worker calls it. */
    fun rotateIfNeeded(dir: File): Boolean {
        val log = File(dir, NAME)
        if (!log.exists() || log.length() < ROTATE_BYTES) return false
        val old = File(dir, OLD)
        if (old.exists() && !old.delete()) return false
        return log.renameTo(old)
    }

    /** The wall-window margin (§3c.3.2). */
    const val WINDOW_MARGIN_MS = 60_000L

    /**
     * Whether [lines] (null = unreadable) show a clock change during the call: one in the note's boot at or after its elapsed start,
     * or, with no elapsed start in the note, one whose wall time is inside `[startWall − 60 s, rawLastModified + 60 s]`.
     */
    fun changedDuring(lines: List<Line>?, noteBoot: Int?, noteStartedElapsedMs: Long?, startWallMs: Long?, rawLastModifiedMs: Long?): Boolean {
        if (lines == null) return true
        return lines.any { l ->
            val byElapsed = noteBoot != null && noteStartedElapsedMs != null && l.bootCount == noteBoot && l.elapsedMs >= noteStartedElapsedMs
            val byWall = noteStartedElapsedMs == null && startWallMs != null && rawLastModifiedMs != null &&
                l.wallMs in (startWallMs - WINDOW_MARGIN_MS)..(rawLastModifiedMs + WINDOW_MARGIN_MS)
            byElapsed || byWall
        }
    }
}
