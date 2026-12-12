/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.NotificationManager
import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.health.ExitEvents.Event
import com.baba.callvault.system.health.ExitEvents.Uncounted
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Android side of the exit counts (W3-G07 §5.3 to §5.5): reads the system's records once, hands them to [ExitEvents], tells what it
 * did not count, and gives the two Home cards ([ForceStopReport], [KillReport]) their state. Every read and write is off the main
 * thread (a binder call, a preference commit). An unreadable history is no card and one always-on line, never a guess.
 *
 * The state is one private file, `cv_exit_events` (not exported: a per-phone nag state, like `cv_maker_steps`): the "told since" stamp
 * (one writer: [onAppStart]) and the two dismissals (the newest event each card was closed at).
 */
object ExitReports {

    private const val FILE = "cv_exit_events"
    private const val KEY_SINCE = "since"
    private const val KEY_FORCE_DISMISSED = "force_dismissed_at"
    private const val KEY_KILL_DISMISSED = "kill_dismissed_at"

    private const val HOUR_MS = 60L * 60 * 1000
    private const val MAX_HOURS = 99_999L

    private val toldStoppersUnreadable = AtomicBoolean(false)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Every counted event the system still keeps, newest first; null when the history could not be read (never an empty list for "unreadable"). */
    fun events(context: Context): List<Event>? = runCatching {
        ExitEvents.read(AppStopHistory.exits(context, 0), context.packageName).events
    }.getOrNull()

    /**
     * At every main-process start: the uncounted line, then the force-stop and kill lines for what is new since the last report. The stamp
     * moves only after the line was handed to the writer, so a crash in between repeats the line (a duplicate, never a gap).
     */
    fun onAppStart(context: Context) {
        val app = context.applicationContext
        try {
            tellSinceLastReport(app)
        } catch (e: RuntimeException) {
            CallEndLog.record(app, SafeLine.of(SystemLines.EXIT_UNKNOWN, Arg.cls(e)))
        } catch (e: LinkageError) {
            // Android 10 has no exit history: a missing method is "unreadable", not a crash at start.
            CallEndLog.record(app, SafeLine.of(SystemLines.EXIT_UNKNOWN, Arg.cls(e)))
        }
    }

    private fun tellSinceLastReport(app: Context) {
        val records = AppStopHistory.exits(app, 0)
        val store = prefs(app)
        val since = store.getLong(KEY_SINCE, 0L)
        val result = ExitEvents.read(records, app.packageName, since)
        if (!result.uncounted.isEmpty) {
            val hoursAgo = ((System.currentTimeMillis() - since) / HOUR_MS).coerceIn(0L, MAX_HOURS).toInt()
            CallEndLog.record(app, uncountedLine(result.uncounted, hoursAgo))
        }
        tellNewEvents(app, result.events, since)
        val newest = records.maxOfOrNull { it.atMillis } ?: return
        if (newest > since) store.edit().putLong(KEY_SINCE, newest).commit()
    }

    /** The §5.3 line: counts and codes only, no descriptions, process names or packages. [sinceHoursAgo] is the age of the last report. */
    fun uncountedLine(u: Uncounted, sinceHoursAgo: Int): SafeLine = SafeLine.of(
        SystemLines.EXIT_UNCOUNTED, Arg.count(sinceHoursAgo),
        Arg.count(u.closedByYou), Arg.count(u.killNotAnchored), Arg.count(u.crash), Arg.count(u.appChange), Arg.count(u.permission),
        Arg.count(u.self), Arg.count(u.dependency), Arg.count(u.userSwitch), Arg.count(u.unknown), Arg.count(u.otherProcess),
        Arg.count(u.processUnknown), unmappedArg(u),
    )

    private fun unmappedArg(u: Uncounted): Arg = Arg.list(
        if (u.unmapped.isEmpty()) {
            listOf(Arg.line(SafeLine.of(SystemLines.EXIT_UNMAPPED_NONE)))
        } else {
            u.unmapped.toSortedMap().map { (code, n) -> Arg.line(SafeLine.of(SystemLines.EXIT_UNMAPPED_CODE, Arg.count(code), Arg.count(n))) }
        },
        ListSep.COMMA_TIGHT,
    )

    private fun tellNewEvents(app: Context, events: List<Event>, since: Long) {
        val now = System.currentTimeMillis()
        if (events.any { it.kind == ExitEvents.Kind.FORCE_STOP && it.atMillis > since }) {
            val recent = ForceStopReport.recent(events, now)
            val named = identified(app, recent)
            CallEndLog.record(app, SafeLine.of(SystemLines.EXIT_FORCE_STOPS, Arg.count(recent.size), Arg.code(ForceStopReport.identifiedOf(named))))
        }
        if (events.any { it.kind == ExitEvents.Kind.BACKGROUND_KILL && it.atMillis > since }) {
            val recent = KillReport.recent(events, now)
            CallEndLog.record(app, SafeLine.of(SystemLines.EXIT_KILLS, Arg.count(recent.size), Arg.code(KillReport.reasonOf(recent))))
        }
    }

    // ---- the force-stop card ----

    /** The card for Home. Off the main thread. */
    fun forceStopCard(context: Context): ForceStopReport.Card = runCatching {
        val app = context.applicationContext
        val events = events(app)
        val now = System.currentTimeMillis()
        val dismissed = prefs(app).getLong(KEY_FORCE_DISMISSED, 0L)
        // Cheap first: the package lookups run only when the card would show.
        if (ForceStopReport.decide(events, now, dismissed, emptyList()) == ForceStopReport.Card.None) return@runCatching ForceStopReport.Card.None
        ForceStopReport.decide(events, now, dismissed, identified(app, ForceStopReport.recent(events.orEmpty(), now)))
    }.getOrDefault(ForceStopReport.Card.None)

    /** Whether the force-stop card shows: item 115's single-stop card gives way to it. Off the main thread. */
    fun forceStopCardShowing(context: Context): Boolean = forceStopCard(context) is ForceStopReport.Card.Show

    /** Installed known stoppers plus installed packages that a force-stop's own text names. */
    private fun identified(app: Context, recent: List<Event>): List<ForceStopReport.Stopper> {
        val out = LinkedHashMap<String, ForceStopReport.Stopper>()
        val known = knownStoppers(app)
        val named = recent.flatMap { ForceStopReport.packagesNamedIn(it.description, app.packageName) }
        for (pkg in known + named) {
            if (pkg in out) continue
            labelOf(app, pkg)?.let { out[pkg] = ForceStopReport.Stopper(pkg, it) }
        }
        return out.values.toList()
    }

    /** The label of an installed package, or null when it is not installed or not visible to us. */
    private fun labelOf(app: Context, pkg: String): String? = try {
        val pm = app.packageManager
        pm.getApplicationInfo(pkg, 0).let { pm.getApplicationLabel(it).toString() }.ifBlank { null }
    } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    private fun knownStoppers(app: Context): List<String> = try {
        parseStoppers(app.resources.openRawResource(R.raw.known_stoppers).bufferedReader().use { it.readText() })
    } catch (e: Exception) {
        if (toldStoppersUnreadable.compareAndSet(false, true)) CallEndLog.record(app, SafeLine.of(SystemLines.EXIT_STOPPERS_UNREADABLE, Arg.cls(e)))
        emptyList()
    }

    /** `res/raw/known_stoppers.txt`: one package per line, `#` starts a comment. */
    fun parseStoppers(text: String): List<String> =
        text.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.toList()

    // ---- the kill message ----

    /** The kill message for the Home card, or null. Off the main thread. */
    fun killCard(context: Context): KillReport.Message? = runCatching {
        val app = context.applicationContext
        val message = KillReport.decide(events(app), System.currentTimeMillis(), prefs(app).getLong(KEY_KILL_DISMISSED, 0L))
        if (KillReport.surface(message, downNoticeUp(app)) == KillReport.Surface.HOME_CARD) message else null
    }.getOrNull()

    /** Whether the keep-alive-down notice (4741) should carry the kill words: the rule holds now, dismissed or not. Off the main thread. */
    fun killWordsForDownNotice(context: Context): Boolean = runCatching {
        KillReport.decide(events(context), System.currentTimeMillis(), 0L) != null
    }.getOrDefault(false)

    /** Whether 4741 is showing; null when the list cannot be read. */
    private fun downNoticeUp(app: Context): Boolean? = runCatching {
        app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == SilentFailureNotifier.ID_KEEPALIVE_DOWN }
    }.getOrNull()

    // ---- dismissals ----

    /** True when the answer was saved; a failed write shows the card again (the safe side), with one typed line. */
    fun dismissForceStop(context: Context, newestAtMillis: Long): Boolean = dismiss(context, KEY_FORCE_DISMISSED, newestAtMillis)

    fun dismissKill(context: Context, newestAtMillis: Long): Boolean = dismiss(context, KEY_KILL_DISMISSED, newestAtMillis)

    private fun dismiss(context: Context, key: String, at: Long): Boolean {
        val ok = try {
            prefs(context).edit().putLong(key, at).commit()
        } catch (e: RuntimeException) {
            CallEndLog.record(context, SafeLine.of(SystemLines.EXIT_DISMISS_NOT_SAVED, Arg.cls(e)))
            return false
        }
        if (!ok) CallEndLog.record(context, SafeLine.of(SystemLines.EXIT_DISMISS_NOT_SAVED, Arg.cls(IllegalStateException::class)))
        return ok
    }

    internal fun forgetForTest() = toldStoppersUnreadable.set(false)
}
