/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ApplicationExitInfo
import com.baba.callvault.system.health.AppStopHistory.ExitRecord

/**
 * The system's exit records turned into EVENTS (W3-G07 §5.3, revision 4): the only place G07 interprets them. Both Home cards
 * ([ForceStopReport], [KillReport]) read events, never raw records. Pure: no Android calls but the `REASON_*` constants.
 *
 * 1. only the main process counts (`processName == package`); the copier (`:drive`) and the locked-boot process (`:locked`) are
 *    dropped, a record with no process name is never assumed to be main;
 * 2. every reason code maps to a [Kind] (the table in [kindOf]); only [Kind.FORCE_STOP] and an ANCHORED [Kind.BACKGROUND_KILL]
 *    (the main process died while the keep-alive held it: importance at most [IMPORTANCE_FOREGROUND_SERVICE]) are counted;
 * 3. one incident is one event: records of the same kind merge into the event's FIRST record's window, never chained (a kill
 *    loop must stay several events). A force-stop merges inside [FORCE_STOP_MERGE_MS]; a kill only on the same pid or inside
 *    [KILL_MERGE_MS] (one process leaves one record, so two pids 3 s apart are two incidents).
 *
 * Known under-counts, accepted (the safe side): a force-stop while the main process was already dead leaves no main record; a
 * kill of a main process that held no foreground service is not a fight (the keep-alive-down notice covers that state); the
 * system keeps a bounded history shared by all our processes, so a heavy `:drive` day can push a main record out before we read it.
 */
object ExitEvents {

    /** `ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE`. */
    const val IMPORTANCE_FOREGROUND_SERVICE = 125

    /** A force-stop can leave a second record when a restart races the kill; a stopped package cannot restart by itself. */
    const val FORCE_STOP_MERGE_MS = 5_000L

    /** A kill merges only inside this window of the event's first record, or on the same pid. */
    const val KILL_MERGE_MS = 1_000L

    /** What a record is, by reason (every `REASON_*` constant 0 to 16). The names are closed words for the always-on line. */
    enum class Kind {
        FORCE_STOP, CLOSED_BY_YOU, BACKGROUND_KILL, CRASH, APP_CHANGE, PERMISSION, SELF, DEPENDENCY, USER_SWITCH, UNKNOWN, UNMAPPED,
    }

    /** One counted incident: its earliest time, the most important importance seen, and the first record's reason and text (for the kill card's words and the stopper's name). */
    data class Event(val atMillis: Long, val kind: Kind, val importance: Int?, val reason: Int, val description: String? = null)

    /** Records that were read but not counted, by cause, since the stamp. [unmapped] holds the OEM reason codes and how many of each. */
    data class Uncounted(
        val closedByYou: Int = 0,
        val killNotAnchored: Int = 0,
        val crash: Int = 0,
        val appChange: Int = 0,
        val permission: Int = 0,
        val self: Int = 0,
        val dependency: Int = 0,
        val userSwitch: Int = 0,
        val unknown: Int = 0,
        val otherProcess: Int = 0,
        val processUnknown: Int = 0,
        val unmapped: Map<Int, Int> = emptyMap(),
    ) {
        val isEmpty: Boolean
            get() = closedByYou + killNotAnchored + crash + appChange + permission + self + dependency + userSwitch + unknown +
                otherProcess + processUnknown == 0 && unmapped.isEmpty()
    }

    /** [events] are every counted incident in the records (newest first); [uncounted] only what is newer than the stamp. */
    data class Result(val events: List<Event>, val uncounted: Uncounted)

    /** The kind of a reason. A USER_REQUESTED exit is a force-stop only when its text says "stop" ([AppStopHistory.isUserStop]). */
    fun kindOf(record: ExitRecord): Kind = when (record.reason) {
        ApplicationExitInfo.REASON_USER_REQUESTED -> when {
            AppStopHistory.isUserStop(record) -> Kind.FORCE_STOP
            // The phone's own cleaner force-stopped it (BabApps #533): a background kill, not the user's Force stop.
            AppStopHistory.classify(record) == AppStopHistory.ExitClass.OEM_STOP -> Kind.BACKGROUND_KILL
            else -> Kind.CLOSED_BY_YOU
        }
        ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_OTHER,
        ApplicationExitInfo.REASON_FREEZER, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> Kind.BACKGROUND_KILL
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> Kind.CRASH
        ApplicationExitInfo.REASON_PACKAGE_UPDATED, ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> Kind.APP_CHANGE
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> Kind.PERMISSION
        ApplicationExitInfo.REASON_EXIT_SELF -> Kind.SELF
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> Kind.DEPENDENCY
        ApplicationExitInfo.REASON_USER_STOPPED -> Kind.USER_SWITCH
        ApplicationExitInfo.REASON_UNKNOWN -> Kind.UNKNOWN
        else -> Kind.UNMAPPED
    }

    /** Whether a kill died while the keep-alive held the process: a cached or unreadable importance is an eviction, not a fight. */
    fun isAnchored(importance: Int?): Boolean = importance != null && importance <= IMPORTANCE_FOREGROUND_SERVICE

    /**
     * [records] (any order) of [packageName]. [sinceMillis] bounds the uncounted tally only (records at or before the last report were
     * already told); events are built from every record, so the 24-hour windows of the cards never depend on the stamp.
     */
    fun read(records: List<ExitRecord>, packageName: String, sinceMillis: Long = 0L): Result {
        var uncounted = Uncounted()
        val counted = mutableListOf<Pair<ExitRecord, Kind>>()
        for (record in records) {
            val fresh = record.atMillis > sinceMillis
            val name = record.processName
            if (name == null) {
                if (fresh) uncounted = uncounted.copy(processUnknown = uncounted.processUnknown + 1)
                continue
            }
            if (name != packageName) {
                if (fresh) uncounted = uncounted.copy(otherProcess = uncounted.otherProcess + 1)
                continue
            }
            val kind = kindOf(record)
            val isCounted = kind == Kind.FORCE_STOP || (kind == Kind.BACKGROUND_KILL && isAnchored(record.importance))
            if (isCounted) {
                counted += record to kind
            } else if (fresh) {
                uncounted = tally(uncounted, record, kind)
            }
        }
        return Result(merge(counted), uncounted)
    }

    private fun tally(u: Uncounted, record: ExitRecord, kind: Kind): Uncounted = when (kind) {
        Kind.CLOSED_BY_YOU -> u.copy(closedByYou = u.closedByYou + 1)
        Kind.BACKGROUND_KILL -> u.copy(killNotAnchored = u.killNotAnchored + 1)
        Kind.CRASH -> u.copy(crash = u.crash + 1)
        Kind.APP_CHANGE -> u.copy(appChange = u.appChange + 1)
        Kind.PERMISSION -> u.copy(permission = u.permission + 1)
        Kind.SELF -> u.copy(self = u.self + 1)
        Kind.DEPENDENCY -> u.copy(dependency = u.dependency + 1)
        Kind.USER_SWITCH -> u.copy(userSwitch = u.userSwitch + 1)
        Kind.UNKNOWN -> u.copy(unknown = u.unknown + 1)
        Kind.UNMAPPED -> u.copy(unmapped = u.unmapped + (record.reason to ((u.unmapped[record.reason] ?: 0) + 1)))
        Kind.FORCE_STOP -> u
    }

    /** One open event while merging: its first record anchors the window. */
    private class Open(val first: ExitRecord, val kind: Kind) {
        var importance: Int? = first.importance
        val pids = mutableSetOf(first.pid)
    }

    private fun merge(counted: List<Pair<ExitRecord, Kind>>): List<Event> {
        val open = mutableListOf<Open>()
        for ((record, kind) in counted.sortedBy { it.first.atMillis }) {
            val into = open.lastOrNull { it.kind == kind && mergesInto(it, record, kind) }
            if (into == null) {
                open += Open(record, kind)
            } else {
                into.pids += record.pid
                into.importance = listOfNotNull(into.importance, record.importance).minOrNull()
            }
        }
        return open.map { Event(it.first.atMillis, it.kind, it.importance, it.first.reason, it.first.description) }.sortedByDescending { it.atMillis }
    }

    private fun mergesInto(event: Open, record: ExitRecord, kind: Kind): Boolean {
        val sinceFirst = record.atMillis - event.first.atMillis
        return when (kind) {
            Kind.FORCE_STOP -> sinceFirst <= FORCE_STOP_MERGE_MS
            else -> sinceFirst <= KILL_MERGE_MS || (record.pid != 0 && record.pid in event.pids)
        }
    }
}
