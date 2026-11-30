/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.health.ClockReading
import com.baba.callvault.data.health.ExpectState
import com.baba.callvault.data.health.ExpectationHistory
import com.baba.callvault.data.health.HistoryWrites
import com.baba.callvault.data.health.ReadingKind
import com.baba.callvault.system.storage.repair.CaptureClock
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines

/**
 * The settings journal (G12-A2, design W3-G12 §3.1, N2-091, #442): one listener on the settings file that writes ONE always-on
 * line per burst, `settings changed: auto_record_outgoing=off, min_duration_seconds=10`, so a report says what changed and when.
 * It also keeps the settings history the gap sweep judges by: a change of one of the four expectation keys is a boundary.
 *
 * Privacy: only keys of [LoggedSetting] are named (our own list; runtime state in the same file is ignored); a value is a switch, a
 * word from a closed list, a number, a count, or no value at all (typed text and folder addresses are never told). The words say
 * "settings changed", never "the user changed": the wizard and an import write too.
 *
 * A burst (an import writes dozens of keys in one apply) is coalesced: changes within [BURST_MS] become one line of at most
 * [MAX_KEYS] keys, then `+n more`.
 */
object SettingsChangeJournal {

    /** Changes inside this window are one line. */
    const val BURST_MS = 500L

    /** At most this many keys are named in one line. */
    const val MAX_KEYS = 20

    private val lock = Any()
    private val pending = LinkedHashSet<LoggedSetting>()
    private var clearedAll = false
    private var flushScheduled = false

    /** The listener is held here: the platform keeps listeners weakly. */
    @Volatile private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var listenedOn: SharedPreferences? = null

    /** Where a flush is scheduled; a test replaces it with an immediate runner. */
    @Volatile internal var scheduler: (Runnable) -> Unit = { Handler(Looper.getMainLooper()).postDelayed(it, BURST_MS) }

    /** Registers the listener on the settings file. Call once from the main process's `onCreate`. */
    fun install(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
        stopListening()
        val l = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> onChange(app, prefs, key) }
        listener = l
        listenedOn = prefs
        prefs.registerOnSharedPreferenceChangeListener(l)
    }

    /**
     * Every start of the main process, off the main thread: the START reading is kept, the first start of this version seeds the
     * history from the live settings, and a live state that differs from the newest entry (a write lost to a kill) is appended as a
     * late boundary. Never throws; a failure is one always-on line.
     */
    fun recordStart(context: Context) {
        val app = context.applicationContext
        runCatching {
            val reading = ClockReading(System.currentTimeMillis(), SystemClock.elapsedRealtime(), CaptureClock.cachedBootCount() ?: CaptureClock.bootCount(app), ReadingKind.START)
            val history = ExpectationHistory.of(app)
            history.repairAtStart(reading, ExpectState.fromPreferences(AppPreferences(app)))
            history.load().unreadableSeqs.forEach { CallEndLog.decision(app, SafeLine.of(DecisionLines.HISTORY_ENTRY_UNREADABLE, Arg.seq(it))) }
        }.onFailure { CallEndLog.decision(app, SafeLine.of(DecisionLines.HISTORY_START_FAILED, Arg.failure(it))) }
    }

    /** A test's way to stop listening and forget a half-collected burst. */
    internal fun forgetForTest() {
        synchronized(lock) { pending.clear(); clearedAll = false; flushScheduled = false }
        stopListening()
        scheduler = { Handler(Looper.getMainLooper()).postDelayed(it, BURST_MS) }
    }

    private fun stopListening() {
        val l = listener
        listenedOn?.let { p -> if (l != null) p.unregisterOnSharedPreferenceChangeListener(l) }
        listener = null
        listenedOn = null
    }

    private fun onChange(app: Context, prefs: SharedPreferences, key: String?) {
        if (key == null) {
            synchronized(lock) { clearedAll = true }
            schedule(app, prefs)
            return
        }
        val setting = LoggedSetting.of(key) ?: return
        if (key in LoggedSetting.EXPECTATION_KEYS) recordBoundary(app)
        synchronized(lock) { pending += setting }
        schedule(app, prefs)
    }

    /** The four settings, read now on the calling (main) thread; the write waits on the history lane (never dropped, never on main). */
    private fun recordBoundary(app: Context) {
        val state = ExpectState.fromPreferences(AppPreferences(app))
        val wall = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val cachedBoot = CaptureClock.cachedBootCount()
        HistoryWrites.post(app) {
            val reading = ClockReading(wall, elapsed, cachedBoot ?: CaptureClock.bootCount(app), ReadingKind.SETTINGS)
            ExpectationHistory.of(app).recordChange(reading, state)
        }
    }

    private fun schedule(app: Context, prefs: SharedPreferences) {
        synchronized(lock) {
            if (flushScheduled) return
            flushScheduled = true
        }
        scheduler(Runnable { flush(app, prefs) })
    }

    private fun flush(app: Context, prefs: SharedPreferences) {
        val (keys, cleared) = synchronized(lock) {
            val taken = pending.toList() to clearedAll
            pending.clear(); clearedAll = false; flushScheduled = false
            taken
        }
        val stored = runCatching { prefs.all }.getOrDefault(emptyMap())
        lineOf(keys, cleared, stored)?.let { CallEndLog.decision(app, it) }
    }

    /** The one line for a burst, or null when nothing loggable changed. Pure: [stored] is the preferences as they are. */
    internal fun lineOf(keys: List<LoggedSetting>, cleared: Boolean, stored: Map<String, Any?>): SafeLine? {
        if (cleared) return SafeLine.of(DecisionLines.SETTINGS_CLEARED)
        if (keys.isEmpty()) return null
        val named = keys.take(MAX_KEYS).map { Arg.line(SafeLine.of(DecisionLines.SETTING_PAIR, Arg.code(it), valueArg(it, stored[it.key]))) }
        val more = keys.size - named.size
        val list = Arg.list(named, ListSep.COMMA)
        return if (more > 0) SafeLine.of(DecisionLines.SETTINGS_CHANGED_MORE, list, Arg.count(more)) else SafeLine.of(DecisionLines.SETTINGS_CHANGED, list)
    }

    /** How a stored value reads in a line: see [LoggedSetting.Kind]. A removed key (back to its default) reads `(cleared)`. */
    internal fun valueArg(setting: LoggedSetting, raw: Any?): Arg = Arg.line(valueLine(setting, raw))

    private fun valueLine(setting: LoggedSetting, raw: Any?): SafeLine {
        if (raw == null) return SafeLine.of(DecisionLines.SETTING_URI_CLEARED)
        return when (setting.kind) {
            LoggedSetting.Kind.SWITCH -> (raw as? Boolean)?.let { SafeLine.of(if (it) DecisionLines.PHONE_ON else DecisionLines.PHONE_OFF) } ?: unread()
            LoggedSetting.Kind.WORD -> (raw as? String)?.let { setting.words?.invoke(it) }?.let { SafeLine.of(DecisionLines.SETTING_COUNT, Arg.code(it)) } ?: unread()
            LoggedSetting.Kind.COUNT -> number(raw)?.let { SafeLine.of(DecisionLines.SETTING_COUNT, Arg.count(it.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())) } ?: unread()
            LoggedSetting.Kind.SECONDS -> number(raw)?.let { SafeLine.of(DecisionLines.SETTING_SECONDS, Arg.count(it.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())) } ?: unread()
            LoggedSetting.Kind.BYTES -> number(raw)?.let { SafeLine.of(DecisionLines.SETTING_BYTES, Arg.bytes(it)) } ?: unread()
            LoggedSetting.Kind.ITEMS -> (raw as? Set<*>)?.let { SafeLine.of(DecisionLines.SETTING_ITEMS, Arg.count(it.size)) } ?: unread()
            LoggedSetting.Kind.TEXT -> SafeLine.of(DecisionLines.SETTING_TEXT_CHANGED)
            LoggedSetting.Kind.LANGUAGE -> (raw as? String)?.let { SafeLine.of(DecisionLines.SETTING_COUNT, Arg.lang(it)) } ?: unread()
            LoggedSetting.Kind.LOCATION -> if ((raw as? String).isNullOrEmpty()) SafeLine.of(DecisionLines.SETTING_URI_CLEARED) else SafeLine.of(DecisionLines.SETTING_URI_SET)
        }
    }

    private fun number(raw: Any?): Long? = (raw as? Int)?.toLong() ?: raw as? Long

    private fun unread(): SafeLine = SafeLine.of(DecisionLines.PHONE_UNREAD)
}
