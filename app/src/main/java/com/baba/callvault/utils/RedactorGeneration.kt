/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

/**
 * Which redactor wrote a line (BabApps #518, round 2). A line that a build of this generation wrote carries `r<N>` right after its
 * 23-character timestamp (`2026-12-04 22:00:20.969 r2 [I] CV:Tag: …`; the crash journal's header has it in the same place). The
 * export tells the two kinds apart by that FACT, not by a guess from the clock:
 * - STAMPED (generation [CURRENT] or newer): written by a redactor that already cleaned its message; kept as it is, re-cleaned
 *   with the current rules only;
 * - UNSTAMPED (an older build, or a stale recorder host left running after an update): its redactor is unknown, so it gets the
 *   strict treatment ([Redaction.clean] with `strict`): the message after a throwable is cut, quoted spans and `{…}` dumps are cut,
 *   loopback ports are cut.
 * The stamp is on the first line of an entry; every later line of the entry inherits its treatment.
 */
internal object RedactorGeneration {

    /** The generation of this build's redactor. Raise it when a redactor change should make earlier lines strict again. */
    const val CURRENT = 2

    /** What follows the timestamp in a line this build writes, space included: ` r2`. */
    const val STAMP = " r$CURRENT"

    /** Length of `yyyy-MM-dd HH:mm:ss.SSS`. */
    const val TIMESTAMP_LENGTH = 23

    /** The generation stamped on [entry]'s first line, or null when it has none (an older build wrote it). */
    fun generationOf(entry: String): Int? {
        val at = TIMESTAMP_LENGTH
        if (entry.length < at + 4 || entry[at] != ' ' || entry[at + 1] != 'r') return null
        val end = RedactionChars.digitsEnd(entry, at + 2)
        if (end == at + 2 || end - (at + 2) > 3 || end >= entry.length || entry[end] != ' ') return null
        return entry.substring(at + 2, end).toInt()
    }

    /** The key=value a native-crash trace file carries in its header line (it has no timestamp to put the stamp after). */
    const val HEADER_KEY = "gen=r$CURRENT"

    /** Whether a trace file's header line carries a generation of [CURRENT] or newer. */
    fun headerStamped(header: String?): Boolean {
        val at = header?.lastIndexOf(" gen=r") ?: -1
        if (header == null || at < 0) return false
        return header.substring(at + 6).takeWhile { it.isDigit() }.toIntOrNull()?.let { it >= CURRENT } == true
    }

    fun isStamped(entry: String): Boolean = (generationOf(entry) ?: 0) >= CURRENT

    /** One entry (a line, or a line with its continuation lines), cleaned in the mode its own stamp calls for. */
    fun cleanEntry(entry: String): String = AppLogger.redact(entry, strict = !isStamped(entry))

    /** One line of [entry], cleaned in the mode [entry]'s own first line calls for. */
    fun cleanLineOf(entry: String, line: String): String = AppLogger.redact(line, strict = !isStamped(entry))

    /** A whole file of entries divided by [separator], each cleaned by its own stamp. */
    fun cleanEntries(text: String, separator: String = "\n\n"): String = text.split(separator).joinToString(separator) { cleanEntry(it) }
}
