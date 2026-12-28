/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The audio policy's accessibility-uid list (BabApps #522): the uids Android never counts as "the last starter" of a microphone
 * capture. The recorder (shell uid 2000) keeps its own uid on it during an app call, so its near capture and the call app's never
 * silence each other. This file only reads the list from `dumpsys media.audio_policy` and does the list arithmetic.
 *
 * The dump prints a header line, then one `UID[i]=n` line each, or `No UIDs present.`:
 * ```
 * 	Accessibility UIDs:
 * 		UID[0]=10320
 * 		UID[1]=2000
 * 	Input Method Service UID=10255
 * ```
 * Any other shape is UNREADABLE (null), never "empty": an empty reading would let a write drop other apps' uids.
 */
internal object A11yUids {

    /** The recorder's own uid (the shell). */
    const val SHELL_UID = 2000

    /** A root host: the list is not used there (root mode is out of scope). */
    const val ROOT_UID = 0

    private const val HEADER = "Accessibility UIDs:"
    private val ENTRY = Regex("""^\s*UID\[(\d{1,4})]=(\d{1,10})\s*$""")
    private const val NONE_PRESENT = "No UIDs present."

    /** The list in [dump], in the order Android prints it; null when [dump] is missing, has no header, or the list is torn. */
    fun parse(dump: String?): List<Int>? {
        if (dump.isNullOrEmpty()) return null
        val lines = dump.lines()
        val at = lines.indexOfFirst { it.trimStart().startsWith(HEADER) }
        if (at < 0) return null
        val rest = lines[at].substringAfter(HEADER).trim()
        if (rest.isNotEmpty() && rest != NONE_PRESENT) return null
        val out = ArrayList<Int>()
        var next = at + 1
        val empty = rest == NONE_PRESENT || lines.getOrNull(next)?.trim() == NONE_PRESENT
        if (empty && rest.isEmpty()) next++
        while (next < lines.size) {
            val row = lines[next].trimStart()
            if (!row.startsWith("UID")) break
            if (empty) return null
            val m = ENTRY.matchEntire(row) ?: return null
            if (m.groupValues[1].toInt() != out.size) return null // a gap or a repeat: torn, not trusted
            out += m.groupValues[2].toIntOrNull() ?: return null
            next++
        }
        if (!empty && out.isEmpty()) return null
        return out
    }

    fun holds(list: List<Int>, uid: Int): Boolean = uid in list

    /** [list] with [uid] appended once; every other uid kept, in order. */
    fun withUid(list: List<Int>, uid: Int): List<Int> = if (uid in list) list else list + uid

    /** [list] without [uid] only; every other uid kept, in order. */
    fun withoutUid(list: List<Int>, uid: Int): List<Int> = list.filter { it != uid }

    /** Capped, for a log line: numbers only. */
    fun text(list: List<Int>): String = if (list.isEmpty()) "none" else list.take(MAX_SHOWN).joinToString(" ") + if (list.size > MAX_SHOWN) " +${list.size - MAX_SHOWN}" else ""

    private const val MAX_SHOWN = 12
}
