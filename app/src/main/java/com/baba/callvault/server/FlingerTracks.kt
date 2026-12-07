/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V

/**
 * AudioFlinger's record tracks, reduced to typed lines (BabApps #523, matrix 5.2 item 3). On Samsung A17 `isClientSilenced` answers null, and the `Sil`
 * column of this table was the only readable flag. The row layout is read from field logs, not from AOSP source:
 * `yes 1136 20054/ 10534 ... 48000 7 00004B00 3840 0 s` = active, id, pid/ uid, ..., rate, source, flags, frames, ?, Sil (s silenced, n not). A dump whose rows
 * do not read that way gives ONE line saying so, never a guess.
 */
internal object FlingerTracks {
    /** One look is bounded: at most this many track lines. */
    const val MAX_ROWS = 8

    /** How long the one dump may take; a slower one is dropped by [BoundedProcess] and said as unreadable. */
    const val READ_MS = 800L

    /** One look in progress: its thread, and whether its lines are all written. */
    class Look internal constructor() {
        @Volatile internal var done = false
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var thread: Thread
            internal set

        /**
         * Called by stop() after the records are released, NEVER waits: when the look is still reading, writes ONE [A11yWord.TRACKS_LATE] line (its rows then
         * reach only the debug log, because the call's diagnostics are read next). Said at most once.
         */
        fun closeOut(startedNanos: () -> Long, sink: (SafeLine) -> Unit) {
            if (done || !closed.compareAndSet(false, true)) return
            sink(none(A11yWord.CALL_END, A11yWord.TRACKS_LATE, (System.nanoTime() - startedNanos()) / 1_000_000L))
        }
    }

    private fun readDump(): String? =
        runCatching { DiagnosticDumps.commandFor("voip_tracks", null)?.let { BoundedProcess.runText(it, READ_MS, "CV:FlingerTracks") } }.getOrNull()

    /** ONE bounded look on its own daemon thread; at most two per call (first mute, call end). Returns the look (null if its thread could not start). [read] is the dump, a seam for tests. */
    fun snapshot(moment: A11yWord, startedNanos: () -> Long, sink: (SafeLine) -> Unit, read: () -> String? = ::readDump): Look? = runCatching {
        val look = Look()
        look.thread = Thread {
            try {
                lines(runCatching(read).getOrNull(), moment, (System.nanoTime() - startedNanos()) / 1_000_000L).forEach(sink)
            } finally { look.done = true }
        }.apply { isDaemon = true; name = "voip-tracks"; start() }
        look
    }.getOrNull()

    private val HEX8 = Regex("[0-9A-Fa-f]{8}")

    /** One row as (uid, source, silenced), or null when the row does not read that way. Token by token: no regex runs over the whole line. */
    private fun row(line: String): Triple<Int, Int, Boolean>? {
        val t = line.trim().split(' ').filter { it.isNotEmpty() }
        if (t.size < 9 || (t[0] != "yes" && t[0] != "no") || !t[2].contains('/') || t.size > 40) return null
        val uid = (if (t[2].endsWith("/")) t[3] else t[2].substringAfter('/')).toIntOrNull() ?: return null
        val sil = t.last().takeIf { it == "s" || it == "n" } ?: return null
        if (!HEX8.matches(t[t.size - 4]) || t[t.size - 3].toIntOrNull() == null || t[t.size - 2].toIntOrNull() == null) return null
        val source = t[t.size - 5].toIntOrNull()?.takeIf { it in 0..999 } ?: return null
        return Triple(uid, source, sil == "s")
    }

    fun lines(dump: String?, moment: A11yWord, atMs: Long): List<SafeLine> {
        if (dump == null) return listOf(none(moment, A11yWord.TRACKS_UNREADABLE, atMs))
        val rows = dump.lineSequence().mapNotNull { row(it) }.toList()
        if (rows.isEmpty()) return listOf(none(moment, A11yWord.TRACKS_NO_ROWS, atMs))
        val out = rows.take(MAX_ROWS).map { (uid, source, silenced) ->
            SafeLine.of(V.RT_A11Y_TRACK, Arg.code(moment), Arg.uid(uid), Arg.status(source), Arg.code(A11yWord.tri(silenced)), Arg.ms(atMs))
        }
        return if (rows.size > MAX_ROWS) out + none(moment, A11yWord.TRACKS_CAPPED, atMs) else out
    }

    private fun none(moment: A11yWord, why: A11yWord, atMs: Long) = SafeLine.of(V.RT_A11Y_TRACKS, Arg.code(moment), Arg.code(why), Arg.ms(atMs))
}
