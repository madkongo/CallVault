/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.merge.MergeGuard
import android.content.Context
import androidx.core.net.toUri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.LibraryWords
import com.baba.callvault.data.recordings.db.DriveCheckBackoffEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.CallGuard
import com.baba.callvault.system.storage.CloudCopyPolicy
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.system.storage.DriveCopier
import com.baba.callvault.system.storage.DriveCopyClient
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.system.storage.DriveCopyProtocol.Presence
import com.baba.callvault.system.storage.RecordingNames
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.safelog.templates.RemovalLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One Drive presence pass (G16 §3.1, N2-127, #373, BabApps #446): which catalogued Drive copies were deleted in Drive itself.
 *
 * Before this the check ran inline on Home's list path and opened Drive documents in the app's own process, the process that records
 * calls, where Android kills it when Drive's process dies (C11). Now it runs only in [DrivePresenceWorker], lists the folder through
 * the copier's MSG_LIST and opens each document through the copier's MSG_PRESENCE, one URI per message with its own
 * [PRESENCE_TIMEOUT_MS] (M11, L2).
 *
 * **Which rows are opened (T3).** A row minted under another folder tree is never opened, only counted (C8). With a complete listing
 * of names, a listed row is present by listing and an unlisted same-tree (or no-tree) row is a candidate; with an empty listing or
 * none, every same-tree row is a blind candidate (R22). A loading listing judges nothing. Candidates are opened only on an unmetered,
 * validated network, at most [MAX_PRESENCE_OPENS] per pass, in name order after the rotation cursor; rows in back-off are skipped.
 *
 * **Answers.** GONE needs a FileNotFoundException with a validated network, both read in the copier. A Drive-only row is forgotten
 * (its data parked, [DriveCatalogRepair.forgetGoneCopy]); a row with a device copy loses its Drive reference only on a blind pass, or
 * on the SECOND listed GONE at least [GONE_CONFIRM_AFTER_MS] after the first, which also marks it `driveGoneAt` (r3 N1). PRESENT means
 * the listing was incomplete: the pass stops. UNKNOWN and a timeout keep the row and count toward back-off (M4). A dead copier leaves
 * the rest unknown and uncounted, and the worker retries.
 */
internal class DrivePresencePass(
    private val context: Context,
    private val openCopier: () -> DriveCopier,
    private val network: () -> Network = { Network.read(context) },
    private val inCall: () -> Boolean = { CallGuard.shouldSkip(context, SafeLine.of(CallLines.GUARD_TRIGGER_DRIVE_PRESENCE)) },
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** The network at the time candidates are chosen. Opens need both: a document open can download it (R22), and GONE needs [validated]. */
    data class Network(val validated: Boolean, val unmetered: Boolean) {
        val opensAllowed: Boolean get() = validated && unmetered

        companion object {
            /** The current network; any failure to read it is "not allowed" (nothing is opened). */
            fun read(context: Context): Network = runCatching {
                val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
                val validated = DocumentProbe.networkValidated(context)
                Network(validated = validated, unmetered = cm != null && cm.activeNetwork != null && !cm.isActiveNetworkMetered)
            }.getOrDefault(Network(validated = false, unmetered = false))
        }
    }

    /** How a pass ended; [word] is what the always-on line says. */
    enum class Stop(val word: String, val template: LibraryLines) {
        DONE("done", LibraryLines.STOP_DONE),
        CAP("cap", LibraryLines.STOP_CAP),
        PRESENT("present", LibraryLines.STOP_PRESENT),
        LOADING("loading", LibraryLines.STOP_LOADING),
        NO_FOLDER("no_folder", LibraryLines.STOP_NO_FOLDER),
        CATALOG_UNREADABLE("catalog_unreadable", LibraryLines.STOP_CATALOG_UNREADABLE),
        COPIER_FAILED("copier_failed", LibraryLines.STOP_COPIER_FAILED),
        TIMEOUTS("timeouts", LibraryLines.STOP_TIMEOUTS),
        CALL("call", LibraryLines.STOP_CALL),
        STOPPED("stopped", LibraryLines.STOP_STOPPED),
    }

    /** What one pass did, for the always-on line and the worker. [listed] is the listing's size, `loading` or `none`. */
    data class Report(
        val rows: Int = 0,
        val otherTree: Int = 0,
        val listed: String = "none",
        val opened: Int = 0,
        val gone: Int = 0,
        val unknown: Int = 0,
        val backoff: Int = 0,
        val marked: Int = 0,
        /** Rows holding a first listed GONE (`driveGoneFirstAt`), other-tree ones included (rv-g16b L1(b)). */
        val doubted: Int = 0,
        val stop: Stop = Stop.DONE,
        val postponedMetered: Boolean = false,
    ) {
        /** A pass that went as far as it could: the next list load may wait [DrivePresenceStamps.CHECK_EVERY_MS]. */
        val completed: Boolean get() = !postponedMetered && stop in setOf(Stop.DONE, Stop.CAP, Stop.PRESENT)

        fun line(): String = safeLine().render()

        /** The always-on line; [listed] is a count, `loading` or `none`. */
        fun safeLine(): SafeLine = SafeLine.of(
            LibraryLines.PRESENCE_PASS,
            Arg.count(rows), Arg.count(otherTree),
            listed.toIntOrNull()?.let { Arg.count(it) } ?: LibraryWords.word(if (listed == "loading") LibraryLines.WORD_LOADING else LibraryLines.WORD_NONE),
            Arg.count(opened), Arg.count(gone), Arg.count(unknown), Arg.count(backoff), Arg.count(marked), Arg.count(doubted),
            LibraryWords.word(stop.template), LibraryWords.word(if (postponedMetered) LibraryLines.WORD_METERED else LibraryLines.WORD_NONE),
        )
    }

    /** What reading the folder through the copier gave. */
    private sealed interface Listed {
        data class Names(val names: Set<String>) : Listed
        data object Loading : Listed
        data object NoAnswer : Listed
        data object CopierDied : Listed
    }

    private val db get() = RecordingDatabase.get(context)

    /** The calls this pass marked, or whose row it forgot, for [RemovalLines.GONE_IN_DRIVE]. */
    private val removed = ArrayList<String>()

    /**
     * Runs one pass. `attempted_at` is written FIRST, whatever happens next (metered, thrown, stopped), so list loads cost at most one
     * pass an hour; `checked_at` only after a completed pass. Writes the always-on line, and the daily back-off summary. The copier is
     * let go at the end. [isStopped] is the worker's stop.
     */
    suspend fun run(isStopped: () -> Boolean = { false }): Report = withContext(Dispatchers.IO) {
        DrivePresenceStamps.recordAttempt(context, now())
        val report = pass(isStopped)
        if (report.completed) DrivePresenceStamps.recordChecked(context, now())
        val passLine: SafeLine = report.safeLine()
        UsbDebuggingEvents.record(context, passLine)
        if (removed.isNotEmpty()) UsbDebuggingEvents.record(context, SafeLine.of(RemovalLines.GONE_IN_DRIVE, Arg.line(RemovedStamps.of(removed))))
        if (report.marked > 0) announceMarked(report.marked)
        dailySummary()
        report
    }

    private suspend fun pass(isStopped: () -> Boolean): Report {
        val folder = AppPreferences(context).getDriveFolderUri() ?: return Report(stop = Stop.NO_FOLDER)
        val all = RecordingCatalog.allOrNull(context) ?: return Report(stop = Stop.CATALOG_UNREADABLE)
        val backoffDao = db.driveCheckBackoffDao()
        backoffDao.pruneUncatalogued(KIND)
        DrivePresenceStamps.pruneCursor(context, all.mapTo(HashSet()) { it.displayName })
        val driveRows = all.filter { it.driveUri != null }
        val (other, mine) = driveRows.partition { DriveCatalogRepair.isStaleReference(it.driveUri!!, folder.toString()) }
        val base = Report(rows = driveRows.size, otherTree = other.size, doubted = all.count { it.driveGoneFirstAt != null })
        // No same-tree row (after a folder change, every row is another tree's): no listing and no copier start (§3.1 step 1).
        if (mine.isEmpty()) return base

        var copier = openCopier()
        try {
            val listed = list(copier, folder)
            val names = when (listed) {
                Listed.CopierDied -> return base.copy(stop = Stop.COPIER_FAILED)
                Listed.Loading -> return base.copy(listed = "loading", stop = Stop.LOADING)
                Listed.NoAnswer -> null
                is Listed.Names -> listed.names
            }
            val listedPass = !names.isNullOrEmpty()
            val listedWord = names?.size?.toString() ?: "none"
            val backoff = backoffDao.all(KIND).associateBy { it.displayName }
            if (listedPass) {
                // Present by listing: a first GONE noted earlier is forgotten, and so is any back-off (a definite answer).
                for (row in mine.filter { it.displayName in names!! }) {
                    db.recordingDao().clearDriveGoneFirstAt(row.displayName)
                    if (row.displayName in backoff) backoffDao.delete(row.displayName, KIND)
                }
            }
            val missing = if (listedPass) mine.filter { it.displayName !in names!! } else mine
            if (missing.isEmpty()) return base.copy(listed = listedWord)
            if (!network().opensAllowed) return base.copy(listed = listedWord, postponedMetered = true)

            val at = now()
            val (waiting, ready) = missing.partition { (backoff[it.displayName]?.nextAt ?: 0L) > at }
            val ordered = rotate(ready.sortedBy { it.displayName }, DrivePresenceStamps.cursor(context))
            var r = base.copy(listed = listedWord, backoff = waiting.size, stop = if (ordered.size > MAX_PRESENCE_OPENS) Stop.CAP else Stop.DONE)
            var timeoutsInRow = 0
            var restarts = 0
            for (row in ordered.take(MAX_PRESENCE_OPENS)) {
                if (isStopped()) { r = r.copy(stop = Stop.STOPPED); break }
                val uri = row.driveUri!!
                r = r.copy(opened = r.opened + 1)
                when (val outcome = copier.call(DriveCopyProtocol.MSG_PRESENCE, DriveCopyProtocol.presenceRequest(uri.toUri()), PRESENCE_TIMEOUT_MS)) {
                    is DriveCopyClient.Outcome.Reply -> {
                        timeoutsInRow = 0
                        DrivePresenceStamps.setCursor(context, row.displayName)
                        when (DriveCopyProtocol.readPresence(outcome.data)) {
                            Presence.GONE -> {
                                if (row.displayName in backoff) backoffDao.delete(row.displayName, KIND)
                                val marked = MergeGuard.unlessHeld(context, row.displayName, MergeGuard.Act.RESCAN) {
                                    if (db.recordingDao().findByName(row.displayName) != row) null
                                    else applyGone(row, uri, listedPass)
                                } ?: continue
                                r = r.copy(gone = r.gone + 1, marked = r.marked + if (marked) 1 else 0)
                            }
                            Presence.PRESENT -> {
                                if (row.displayName in backoff) backoffDao.delete(row.displayName, KIND)
                                db.recordingDao().clearDriveGoneFirstAt(row.displayName)
                                r = r.copy(stop = Stop.PRESENT)
                                break
                            }
                            Presence.UNKNOWN -> {
                                countUnknown(row.displayName)
                                r = r.copy(unknown = r.unknown + 1)
                            }
                        }
                    }
                    DriveCopyClient.Outcome.TimedOut -> {
                        countUnknown(row.displayName)
                        r = r.copy(unknown = r.unknown + 1)
                        timeoutsInRow++
                        // Two timeouts in a row, or a third restart, end the pass: the rest are unknown and not counted (r3 L2).
                        if (timeoutsInRow >= MAX_TIMEOUTS_IN_ROW || restarts >= MAX_COPIER_RESTARTS) { r = r.copy(stop = Stop.TIMEOUTS); break }
                        // A copier is never restarted during a call (binding and ending processes must not churn then).
                        if (inCall()) { r = r.copy(stop = Stop.CALL); break }
                        copier.close()
                        copier = openCopier()
                        restarts++
                    }
                    DriveCopyClient.Outcome.Died, DriveCopyClient.Outcome.Stopped -> { r = r.copy(stop = Stop.COPIER_FAILED); break }
                }
            }
            return r
        } finally {
            copier.close()
        }
    }

    /** Lists the Drive folder through the copier's MSG_LIST (M11); a dot-name or staging name is no recording (r3 N3). */
    private suspend fun list(copier: DriveCopier, folder: android.net.Uri): Listed =
        when (val outcome = copier.call(DriveCopyProtocol.MSG_LIST, DriveCopyProtocol.listRequest(folder), CloudCopyPolicy.LIST_TIMEOUT_MS)) {
            is DriveCopyClient.Outcome.Reply -> {
                val listing = DriveCopyProtocol.readListing(outcome.data)
                when {
                    listing != null -> Listed.Names(listing.names.filterNot(RecordingNames::isNeverARecording).toSet())
                    DriveCopyProtocol.isLoadingReply(outcome.data) -> Listed.Loading
                    else -> Listed.NoAnswer
                }
            }
            else -> Listed.CopierDied
        }

    /**
     * One GONE for [row] (§3.1 answers table). A Drive-only row, or any row on a blind pass, is forgotten as before (a device copy then
     * heals by re-upload). A row with a device copy on a listed pass keeps its reference on the first reading; the second listed GONE
     * at least [GONE_CONFIRM_AFTER_MS] later drops it and marks the row. Every write is pinned to [uri]. True when the row was marked.
     */
    private suspend fun applyGone(row: RecordingEntry, uri: String, listedPass: Boolean): Boolean {
        if (row.localUri == null || !listedPass) {
            DriveCatalogRepair.forgetGoneCopy(context, uri)
            if (db.recordingDao().findByUri(uri) == null) removed += row.displayName // its row is kept when its data could not be set aside
            return false
        }
        val dao = db.recordingDao()
        val at = now()
        val first = row.driveGoneFirstAt
        if (first == null || first > at) {
            // No first reading yet (or one stamped in the future by a clock change: its age is unknown, so it is taken again).
            if (first != null) dao.clearDriveGoneFirstAt(row.displayName)
            dao.setDriveGoneFirstAt(row.displayName, uri, at)
            return false
        }
        if (at - first < GONE_CONFIRM_AFTER_MS) return false
        return (dao.dropDriveAsGone(row.displayName, uri, at) > 0).also { if (it) removed += row.displayName }
    }

    /**
     * This pass marked [marked] calls deleted in Drive (G16 §4.4, carry (a)): the always-on line and ONE notice for the pass (the decision
     * key is the pass itself, never a time). True to its words because the sweep and the catch-up skip marked rows; "still on this
     * phone" holds because a mark needs a device copy ([RecordingDao.dropDriveAsGone]) and a marked row is never moved.
     */
    private fun announceMarked(marked: Int) {
        UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.PRESENCE_MARKED_DELETED, Arg.count(marked)))
        val shown = runCatching { com.baba.callvault.system.health.SilentFailureNotifier.warnDriveCallsMarkedDeleted(context, marked) }.getOrDefault(false)
        if (!shown) UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.PRESENCE_NOTICE_NOT_SHOWN))
    }

    private suspend fun countUnknown(name: String) {
        val dao = db.driveCheckBackoffDao()
        val count = (dao.find(name, KIND)?.unknownCount ?: 0) + 1
        dao.upsert(DriveCheckBackoffEntry(name, KIND, count, backoffNextAt(count, now())))
    }

    /** Once a day (keyed by the day, not a time window): how many Drive copies are waiting in back-off. */
    private suspend fun dailySummary() {
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(now()))
        if (!DrivePresenceStamps.takeSummaryDay(context, day)) return
        val waiting = com.baba.callvault.utils.runCatchingSuspend { db.driveCheckBackoffDao().waitingCount(KIND, now()) }.getOrNull()
        val rows: Arg = if (waiting == null) LibraryWords.word(LibraryLines.WORD_UNREADABLE) else Arg.count(waiting)
        UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.PRESENCE_BACKOFF_ROWS, rows))
    }

    companion object {
        /** The `kind` of this pass's back-off rows (G16-C's move proof uses `PROOF`). */
        const val KIND = "PRESENCE"

        /** The most documents one pass opens (R22). */
        const val MAX_PRESENCE_OPENS = 25

        /** Each open's own limit (L2): no answer by then is UNKNOWN for that URI, and the copier is restarted for the next. */
        const val PRESENCE_TIMEOUT_MS = 15_000L

        /** A device-copy row is marked deleted in Drive only by a second listed GONE at least this long after the first (r3 N1). */
        const val GONE_CONFIRM_AFTER_MS = 24 * 60 * 60_000L

        private const val MAX_TIMEOUTS_IN_ROW = 2
        private const val MAX_COPIER_RESTARTS = 2
        private const val BACKOFF_AFTER = 3
        private const val DAY_MS = 24 * 60 * 60_000L
        private const val BACKOFF_FIRST_MS = 7 * DAY_MS
        private const val BACKOFF_MAX_MS = 30 * DAY_MS

        /**
         * When a row with [unknownCount] UNKNOWN or TIMEOUT answers in a row is asked again (M4): at once below 3; from the third,
         * 7 days, doubling with each further one, at most 30 days.
         */
        fun backoffNextAt(unknownCount: Int, now: Long): Long {
            if (unknownCount < BACKOFF_AFTER) return 0L
            val doublings = (unknownCount - BACKOFF_AFTER).coerceAtMost(4)
            return now + minOf(BACKOFF_FIRST_MS shl doublings, BACKOFF_MAX_MS)
        }

        /** [sorted] taken from the first name after [cursor], wrapping at the end; the cursor is an order only, never a verdict. */
        internal fun rotate(sorted: List<RecordingEntry>, cursor: String?): List<RecordingEntry> {
            if (cursor == null) return sorted
            val at = sorted.indexOfFirst { it.displayName > cursor }
            return if (at <= 0) sorted else sorted.subList(at, sorted.size) + sorted.subList(0, at)
        }
    }
}
