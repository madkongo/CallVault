/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.system.health.ExitEvents.Event
import com.baba.callvault.system.health.ExitEvents.Kind

/**
 * Force-stops, counted as EVENTS and told when they repeat (W3-G07 §5.4, NH1). Pure. Whoever stopped CallVault (Settings, Active apps,
 * adb, a Shizuku tool, a cleaner) is NOT claimed: a package is named only when positively identified, as an installed known stopper
 * or an installed package that the exit text itself names. One force-stop is item 115's own notice ([UserStopNotice]); this card is
 * for two or more in 24 hours, and while it shows, item 115's Home card is not shown as well.
 */
object ForceStopReport {

    /** How many force-stops inside [WINDOW_MS] make the card. */
    const val MIN_EVENTS = 2
    const val WINDOW_MS = 24L * 60 * 60 * 1000

    /** An installed package that can stop apps: its id for App info, and the label the user knows it by. */
    data class Stopper(val packageName: String, val label: String)

    sealed interface Card {
        data object None : Card

        /** [count] force-stops in the window; [named] is empty (not identified), one (named) or several (the generic sentence). */
        data class Show(val count: Int, val named: List<Stopper>, val newestAtMillis: Long) : Card
    }

    /** Packages never named as a stopper: our own, the system's own screens and the shell (a user or `adb` act is not "another app"). */
    private val NEVER_NAMED = setOf("com.android.settings", "com.android.systemui", "com.android.shell", "android")

    /** The force-stop events of the last 24 hours, newest first. */
    fun recent(events: List<Event>, nowMillis: Long): List<Event> =
        events.filter { it.kind == Kind.FORCE_STOP && nowMillis - it.atMillis in 0..WINDOW_MS }.sortedByDescending { it.atMillis }

    /**
     * The card. [events] null = the history could not be read: no card (never a guess). [identified] are the installed packages
     * that were positively identified ([installedNamed] over the events' texts plus the installed known stoppers).
     */
    fun decide(events: List<Event>?, nowMillis: Long, dismissedAtMillis: Long, identified: List<Stopper>): Card {
        if (events == null) return Card.None
        val recent = recent(events, nowMillis)
        if (recent.size < MIN_EVENTS) return Card.None
        val newest = recent.first().atMillis
        if (newest <= dismissedAtMillis) return Card.None
        return Card.Show(recent.size, identified.distinctBy { it.packageName }.sortedBy { it.packageName }, newest)
    }

    /** The always-on word for how well the stopper was identified. */
    enum class Identified { NO, YES, MANY }

    fun identifiedOf(named: List<Stopper>): Identified = when (named.distinctBy { it.packageName }.size) {
        0 -> Identified.NO
        1 -> Identified.YES
        else -> Identified.MANY
    }

    /**
     * The packages an exit text names: dotted words ("com.vendor.app"), without our own, the system's screens and the shell. Only a
     * candidate; the caller keeps the ones that are installed. Order of first appearance.
     */
    fun packagesNamedIn(description: String?, ownPackage: String): List<String> {
        if (description.isNullOrBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        var i = 0
        while (i < description.length) {
            if (!isNameChar(description[i])) { i++; continue }
            var end = i
            while (end < description.length && isNameChar(description[end])) end++
            val word = description.substring(i, end).trim('.')
            val parts = word.split('.')
            if (parts.size >= 2 && parts.all { it.isNotEmpty() && it.first().isLetter() } && word != ownPackage && word !in NEVER_NAMED) out += word
            i = end
        }
        return out.toList()
    }

    private fun isNameChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == '.'
}
