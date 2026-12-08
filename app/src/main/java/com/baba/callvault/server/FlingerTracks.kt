/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V

/**
 * AudioFlinger's record tracks, reduced to typed lines (BabApps #523, matrix 5.2 item 3). On Samsung A17 `isClientSilenced` answers null, and the `Sil`
 * column of this table was the only readable flag. The row layout is read from field logs, not from AOSP source:
 * `yes 1136 20054/ 10534 ... 48000 7 00004B00 3840 0 s` = active, id, pid/ uid, ..., rate, source, server, frames, ready, Sil (s silenced, n not). The OnePlus 12
 * (Android 16) adds two columns after Sil: `... 48000 7 00043440 2880 0 n 0.06 t` = latency, then one letter. A dump whose rows do not read either way gives
 * ONE line saying so, never a guess. Rows of the dump's "Local log" history (led by a dash) are old and never read.
 */
internal object FlingerTracks {
    /** One look is bounded: at most this many track lines. */
    const val MAX_ROWS = 8

    /** How long the one dump may take; a slower one is dropped by [BoundedProcess] and said as unreadable. */
    const val READ_MS = 800L

    /** One look in progress: its thread, and which side said its ONE always-on result (the look itself, or the call end saying it was late). */
    class Look internal constructor() {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        /** True for the first caller only: whoever gets it writes the look's always-on line(s). */
        internal fun claim(): Boolean = closed.compareAndSet(false, true)
        lateinit var thread: Thread
            internal set

        /**
         * Called by stop() after the records are released, NEVER waits: when the look is still reading, writes ONE [A11yWord.TRACKS_LATE] line (its rows then
         * go to the debug log only, so one look is one always-on line). Said at most once, and not at all when the look already said its result.
         */
        fun closeOut(startedNanos: () -> Long, sink: (SafeLine) -> Unit) {
            if (!claim()) return
            sink(none(A11yWord.CALL_END, A11yWord.TRACKS_LATE, (System.nanoTime() - startedNanos()) / 1_000_000L))
        }
    }

    private fun lateToDebugLog(line: SafeLine) = AppLogger.d("CV:FlingerTracks", "after the call end: ${line.render()}")

    private fun readDump(): String? =
        runCatching { DiagnosticDumps.commandFor("voip_tracks", null)?.let { BoundedProcess.runText(it, READ_MS, "CV:FlingerTracks") } }.getOrNull()

    /** ONE bounded look on its own daemon thread; at most two per call (first mute, call end). Returns the look (null if its thread could not start). [read] is the dump, a seam for tests. */
    fun snapshot(
        moment: A11yWord, startedNanos: () -> Long, sink: (SafeLine) -> Unit, read: () -> String? = ::readDump, late: (SafeLine) -> Unit = ::lateToDebugLog,
    ): Look? = runCatching {
        val look = Look()
        look.thread = Thread {
            val out = lines(runCatching(read).getOrNull(), moment, (System.nanoTime() - startedNanos()) / 1_000_000L)
            out.forEach(if (look.claim()) sink else late) // the call end already said TRACKS_LATE: these rows are for the debug log only
        }.apply { isDaemon = true; name = "voip-tracks"; start() }
        look
    }.getOrNull()

    private val HEX8 = Regex("[0-9A-Fa-f]{8}")
    private const val MAX_TOKENS = 40

    /** Where the Sil column is in [t]: the last token (older phones), or three from the end when the latency and a one-letter column follow (OnePlus 12); -1 when neither. */
    private fun silIndex(t: List<String>): Int {
        fun isSil(i: Int) = i >= 0 && (t[i] == "s" || t[i] == "n")
        val last = t.size - 1
        return when {
            isSil(last) -> last
            t.size >= 3 && t[last].length == 1 && t[last][0].isLetter() && t[last - 1].toDoubleOrNull() != null && isSil(last - 2) -> last - 2
            else -> -1
        }
    }

    /** One row as (uid, source, silenced), or null when the row does not read that way. Token by token: no regex runs over the whole line. A leading "|" is the debug log's row joiner. */
    private fun row(line: String): Triple<Int, Int, Boolean>? {
        val t = line.trim().removePrefix("|").trim().split(' ').filter { it.isNotEmpty() }
        if (t.size < 9 || t.size > MAX_TOKENS || (t[0] != "yes" && t[0] != "no") || !t[2].contains('/')) return null
        val uid = (if (t[2].endsWith("/")) t[3] else t[2].substringAfter('/')).toIntOrNull() ?: return null
        val sil = silIndex(t).takeIf { it >= 5 } ?: return null
        if (!HEX8.matches(t[sil - 3]) || t[sil - 2].toIntOrNull() == null || t[sil - 1].toIntOrNull() == null) return null
        val source = t[sil - 4].toIntOrNull()?.takeIf { it in 0..999 } ?: return null
        return Triple(uid, source, t[sil] == "s")
    }

    private const val LOG_ROW_JOINER = " | "

    fun lines(dump: String?, moment: A11yWord, atMs: Long): List<SafeLine> {
        if (dump == null) return listOf(none(moment, A11yWord.TRACKS_UNREADABLE, atMs))
        val rows = dump.lineSequence().flatMap { it.split(LOG_ROW_JOINER).asSequence() }.mapNotNull { row(it) }.toList() // the debug log shows rows joined by a bar: read that form too
        if (rows.isEmpty()) return listOf(none(moment, A11yWord.TRACKS_NO_ROWS, atMs))
        val out = rows.take(MAX_ROWS).map { (uid, source, silenced) ->
            SafeLine.of(V.RT_A11Y_TRACK, Arg.code(moment), Arg.uid(uid), Arg.status(source), Arg.code(A11yWord.tri(silenced)), Arg.ms(atMs))
        }
        return if (rows.size > MAX_ROWS) out + none(moment, A11yWord.TRACKS_CAPPED, atMs) else out
    }

    private fun none(moment: A11yWord, why: A11yWord, atMs: Long) = SafeLine.of(V.RT_A11Y_TRACKS, Arg.code(moment), Arg.code(why), Arg.ms(atMs))
}
