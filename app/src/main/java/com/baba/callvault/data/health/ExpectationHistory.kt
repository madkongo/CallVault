/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import android.content.SharedPreferences
import com.baba.callvault.utils.DurablePrefs

/**
 * The settings history and the paired clock readings the gap sweep judges by (G12-A2, design W3-G12 §3.2, N2-088), in
 * `cv_setup_health`. Entries are stored one per key (`exp_<seq>`) and readings one per key (`rd_<seq>`), so one damaged value never hides
 * the others.
 *
 * Every write is a `commit()`, off the main thread: the history lane ([HistoryWrites]) or the Home
 * sweep's IO thread. At most [MAX_ENTRIES] entries and [MAX_READINGS] readings; when entries are trimmed, `since` moves to the oldest kept.
 */
@DurablePrefs(offMain = "HistoryWrites (a single-lane Dispatchers.IO dispatcher) and the Home sweep on Dispatchers.IO")
class ExpectationHistory(private val prefs: SharedPreferences) {

    /** One stored boundary with its sequence number. An unreadable entry has a boundary with no state. */
    data class Entry(val seq: Long, val boundary: ExpectBoundary)

    /** What is stored. [sinceMs] null: no history yet (never seeded). */
    class Loaded(val sinceMs: Long?, val entries: List<Entry>, val readings: List<ClockReading>) {
        val unreadableSeqs: List<Long> get() = entries.filter { it.boundary.state == null }.map { it.seq }
    }

    /** Everything stored. Throws when the preferences cannot be read: the sweep then keeps every call pending. */
    fun load(): Loaded {
        val all = prefs.all
        val entries = all.entries.mapNotNull { (k, v) -> seqOf(k, ENTRY_PREFIX)?.let { Entry(it, parseEntry(v as? String)) } }.sortedBy { it.seq }
        val readings = all.entries.mapNotNull { (k, v) -> seqOf(k, READING_PREFIX)?.let { s -> parseReading(v as? String)?.let { s to it } } }
            .sortedBy { it.first }.map { it.second }
        return Loaded((all[KEY_SINCE] as? Long)?.takeIf { it > 0L }, entries, readings)
    }

    /** First start of this version: [state] becomes the seed at [reading], only when there is no history. True when it seeded. */
    fun seedIfAbsent(reading: ClockReading, state: ExpectState): Boolean = synchronized(LOCK) {
        if (prefs.contains(KEY_SINCE)) return@synchronized false
        val editor = prefs.edit().putLong(KEY_SINCE, reading.wallMs)
        putEntry(editor, nextSeq(), ExpectBoundary.at(state, reading.wallMs, reading.bootCount), reading)
        putReading(editor, reading)
        editor.commit()
    }

    /** One of the four settings changed: the new [state] is a boundary at [reading], unless it equals the newest entry. */
    fun recordChange(reading: ClockReading, state: ExpectState): Boolean = synchronized(LOCK) {
        val loaded = load()
        val editor = prefs.edit()
        if (loaded.sinceMs == null) editor.putLong(KEY_SINCE, reading.wallMs)
        val added = loaded.entries.lastOrNull()?.boundary?.state != state
        if (added) putEntry(editor, nextSeq(), ExpectBoundary.at(state, reading.wallMs, reading.bootCount), reading)
        putReading(editor, reading)
        trim(editor, loaded, added)
        editor.commit()
    }

    /**
     * Every app start: the START [reading] is kept, and when the live [state] differs from the newest entry (an entry lost to a kill
     * before its commit, or an unreadable one), a boundary marked late is appended. Its position is the span since the previous start.
     * Returns whether a late entry was appended; seeds instead when there is no history.
     */
    fun repairAtStart(reading: ClockReading, live: ExpectState): Boolean = synchronized(LOCK) {
        val loaded = load()
        if (loaded.sinceMs == null) { seedIfAbsent(reading, live); return@synchronized false }
        val editor = prefs.edit()
        val differs = loaded.entries.lastOrNull()?.boundary?.state != live
        if (differs) {
            val from = loaded.readings.lastOrNull { it.kind == ReadingKind.START }?.wallMs ?: loaded.sinceMs
            putEntry(editor, nextSeq(), ExpectBoundary(live, reading.wallMs, from.coerceAtMost(reading.wallMs), late = true, bootCount = reading.bootCount), reading)
        }
        putReading(editor, reading)
        trim(editor, loaded, differs)
        editor.commit()
        differs
    }

    /** One more clock reading (a sweep, an observed call end, a shutdown), committed before this returns. */
    fun addReading(reading: ClockReading): Boolean = synchronized(LOCK) {
        val editor = prefs.edit()
        putReading(editor, reading)
        trimReadings(editor)
        editor.commit()
    }

    private fun putEntry(editor: SharedPreferences.Editor, seq: Long, b: ExpectBoundary, reading: ClockReading) {
        val s = b.state ?: return
        editor.putString(ENTRY_PREFIX + seq, listOf(b.wallMs, reading.elapsedMs, b.bootCount, flag(s.master), flag(s.carrier), flag(s.autoIn), flag(s.autoOut), flag(b.late), b.fromWallMs).joinToString(","))
    }

    private fun putReading(editor: SharedPreferences.Editor, r: ClockReading) {
        editor.putString(READING_PREFIX + nextReadingSeq(), "${r.wallMs},${r.elapsedMs},${r.bootCount},${r.kind.code}")
    }

    /** The oldest entries and readings beyond the caps go; `since` moves to the oldest kept entry. */
    private fun trim(editor: SharedPreferences.Editor, loaded: Loaded, added: Boolean) {
        val extra = loaded.entries.size + (if (added) 1 else 0) - MAX_ENTRIES
        if (extra > 0) {
            loaded.entries.take(extra).forEach { editor.remove(ENTRY_PREFIX + it.seq) }
            loaded.entries.getOrNull(extra)?.boundary?.takeIf { it.state != null }?.let { editor.putLong(KEY_SINCE, it.wallMs) }
        }
        trimReadings(editor)
    }

    private fun trimReadings(editor: SharedPreferences.Editor) {
        val keys = prefs.all.keys.mapNotNull { seqOf(it, READING_PREFIX) }.sorted()
        val extra = keys.size + 1 - MAX_READINGS
        if (extra > 0) keys.take(extra).forEach { editor.remove(READING_PREFIX + it) }
    }

    private fun nextSeq(): Long = (prefs.all.keys.mapNotNull { seqOf(it, ENTRY_PREFIX) }.maxOrNull() ?: 0L) + 1L

    private fun nextReadingSeq(): Long = (prefs.all.keys.mapNotNull { seqOf(it, READING_PREFIX) }.maxOrNull() ?: 0L) + 1L

    companion object {
        /** One lock for every instance: the history lives in one preferences file, written from the writer and the sweep. */
        internal val LOCK = Any()

        const val MAX_ENTRIES = 64
        const val MAX_READINGS = 256
        private const val FILE_NAME = "cv_setup_health"
        private const val KEY_SINCE = "exp_since"
        private const val ENTRY_PREFIX = "exp_"
        private const val READING_PREFIX = "rd_"
        private const val ENTRY_FIELDS = 9
        private const val READING_FIELDS = 4

        fun of(context: Context): ExpectationHistory =
            ExpectationHistory(context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE))

        private fun flag(b: Boolean) = if (b) 1 else 0

        private fun seqOf(key: String, prefix: String): Long? =
            if (key.startsWith(prefix) && key != KEY_SINCE) key.substring(prefix.length).takeIf { it.isNotEmpty() && it.all(Char::isDigit) && it.length < 18 }?.toLongOrNull() else null

        private val UNREADABLE = ExpectBoundary(null, -1L, -1L, late = false)

        private fun parseEntry(raw: String?): ExpectBoundary {
            val p = raw?.split(',') ?: return UNREADABLE
            if (p.size != ENTRY_FIELDS) return UNREADABLE
            val wall = p[0].toLongOrNull()?.takeIf { it >= 0 } ?: return UNREADABLE
            val from = p[8].toLongOrNull()?.takeIf { it >= 0 } ?: return UNREADABLE
            val flags = p.subList(3, 8).map { f -> if (f == "1") true else if (f == "0") false else return UNREADABLE }
            p[1].toLongOrNull() ?: return UNREADABLE
            val boot = p[2].toIntOrNull() ?: return UNREADABLE
            return ExpectBoundary(ExpectState(flags[0], flags[1], flags[2], flags[3]), wall, from, late = flags[4], bootCount = boot)
        }

        private fun parseReading(raw: String?): ClockReading? {
            val p = raw?.split(',') ?: return null
            if (p.size != READING_FIELDS) return null
            val kind = ReadingKind.entries.firstOrNull { it.code.toString() == p[3] } ?: return null
            return ClockReading(p[0].toLongOrNull() ?: return null, p[1].toLongOrNull() ?: return null, p[2].toIntOrNull() ?: return null, kind)
        }
    }
}
