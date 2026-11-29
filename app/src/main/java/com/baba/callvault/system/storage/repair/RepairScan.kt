/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.recordings.db.RepairScanStateEntry
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RepairLines

import com.baba.callvault.data.recordings.db.RecordingEntry

/**
 * The one-time look for 2.5.1's already-published cut-off files (G02-E2; design §5c "Finding them", E7; brief correction 2). Pure.
 *
 * The source is the CATALOG, never a listing of the folder: `.m4a` rows with no remembered length whose device copy is on a
 * device-local provider. A Drive-only row or a document of any other provider is never opened (counted as `skipped_cloud`). A merge
 * output or part, an original already superseded or queued, and a saved "(not playable)" raw are never queued. Each check is a
 * header-only box walk inside its own 5 s bound; the run stops at 60 s, at 500 files, or after 3 timeouts (a timed-out read keeps
 * running in the background, so more would pile up threads). A timeout or an error is UNKNOWN: the row is skipped and counted, and
 * the scan is not complete, so it runs again at the next start.
 */
object RepairScan {

    const val OPEN_CAP_MS = 5_000L
    const val TOTAL_CAP_MS = 60_000L
    const val MAX_FILES = 500
    const val MAX_TIMEOUTS = 3

    /** What one header walk said. */
    enum class Check { CUT_OFF, FINE, UNKNOWN, TIMED_OUT }

    data class Report(
        val checked: Int, val broken: List<RecordingEntry>, val skippedCloud: Int, val skippedUnknown: Int,
        /** Null when every eligible row was checked; else why the run stopped short. */
        val stoppedBy: String?,
        /** The last catalog name this run handled (checked, skipped or excluded), in name order: where the next run starts. */
        val cursor: String? = null,
        /** The rows this run could not read: (reason, name), reason `timeout` or `unreadable`. */
        val unknownRows: List<Pair<String, String>> = emptyList(),
    ) {
        /** This run reached the end of the catalog (in name order). */
        val reachedEnd: Boolean get() = stoppedBy == null
        val complete: Boolean get() = stoppedBy == null && skippedUnknown == 0
        fun line(): SafeLine = SafeLine.of(
            RepairLines.RP_SCAN_LINE, Arg.count(checked), Arg.count(broken.size), Arg.count(skippedCloud), Arg.count(skippedUnknown),
            RepairLog.word(
                when (stoppedBy) {
                    null -> RepairLines.RP_WORD_NONE
                    "files" -> RepairLines.RP_SCAN_STOP_FILES
                    "time" -> RepairLines.RP_SCAN_STOP_TIME
                    "timeouts" -> RepairLines.RP_SCAN_STOP_TIMEOUTS
                    else -> RepairLines.RP_SCAN_STOP_UNLISTED
                },
            ),
        )
    }

    /** A device-local document: the external-storage provider or a plain file. Anything else may be a cloud document. */
    fun isLocal(uri: String?): Boolean {
        if (uri == null) return false
        if (uri.startsWith("file:")) return true
        if (!uri.startsWith("content://")) return false
        return uri.removePrefix("content://").substringBefore('/') == LOCAL_AUTHORITY
    }

    const val LOCAL_AUTHORITY = "com.android.externalstorage.documents"

    /** The rows the scan looks at, before any locality rule: cut-off 2.5.1 recordings are `.m4a` and never got a length. */
    fun candidate(row: RecordingEntry): Boolean = row.displayName.endsWith(".m4a", ignoreCase = true) && row.durationSeconds == null

    /** Names never queued: merge outputs and parts, originals superseded or already queued, and our own "(not playable)" saves. */
    fun excluded(name: String, merged: Set<String>, superseded: Set<String>, queued: Set<String>): Boolean =
        name in merged || name in superseded || name in queued || name.contains(NOT_PLAYABLE_MARK) || name.contains(REPAIRED_MARK)

    private const val NOT_PLAYABLE_MARK = " (not playable)."
    private const val REPAIRED_MARK = " (repaired)"

    fun run(
        rows: List<RecordingEntry>,
        merged: Set<String>,
        superseded: Set<String>,
        queued: Set<String>,
        elapsedMs: () -> Long,
        startAfter: String? = null,
        check: (RecordingEntry) -> Check,
    ): Report {
        val started = elapsedMs()
        var checked = 0
        var cloud = 0
        var unknown = 0
        var timeouts = 0
        var stopped: String? = null
        val broken = ArrayList<RecordingEntry>()
        var cursor = startAfter
        val unknownRows = ArrayList<Pair<String, String>>()
        for (row in rows.filter { startAfter == null || it.displayName > startAfter }.sortedBy { it.displayName }) {
            if (!candidate(row) || excluded(row.displayName, merged, superseded, queued)) { cursor = row.displayName; continue }
            if (!isLocal(row.localUri)) { cloud++; cursor = row.displayName; continue }
            if (checked >= MAX_FILES) { stopped = "files"; break }
            if (elapsedMs() - started >= TOTAL_CAP_MS) { stopped = "time"; break }
            if (timeouts >= MAX_TIMEOUTS) { stopped = "timeouts"; break }
            checked++
            cursor = row.displayName
            when (check(row)) {
                Check.CUT_OFF -> broken += row
                Check.FINE -> Unit
                Check.UNKNOWN -> { unknown++; unknownRows += REASON_UNREADABLE to row.displayName }
                Check.TIMED_OUT -> { unknown++; timeouts++; unknownRows += REASON_TIMEOUT to row.displayName }
            }
        }
        return Report(checked, broken, cloud, unknown, stopped, cursor, unknownRows)
    }

    const val REASON_TIMEOUT = "timeout"
    const val REASON_UNREADABLE = "unreadable"
    const val REASON_NOT_QUEUED = "not_queued"

    /** A pass that met an unreadable row starts over at most this many times in total; then the scan completes (review E2r2-1). */
    const val MAX_RESTARTS = 3

    /**
     * The scan state after a run (Kotlin review LOW 2; review E2r2-1). Short of the end: keep the cursor and add this run's unreadable
     * rows ([unqueued] too: found rows that could not be queued). At the end of a clean pass: done. At the end of a pass with unreadable
     * rows: start over at the next start, at most [MAX_RESTARTS] times in total; after that the scan is done and the rows it never could
     * read stay recorded in [RepairScanStateEntry.skipped], so it never re-runs at every app start. Pure.
     */
    fun nextState(prev: RepairScanStateEntry?, report: Report, unqueued: List<Pair<String, String>>, nowMs: Long): RepairScanStateEntry {
        val restarts = prev?.restarts ?: 0
        val skipped = (prev?.skipped.orEmpty().split('\n').filter { it.isNotEmpty() } +
            (report.unknownRows + unqueued).map { (reason, name) -> "$reason\t$name" }).distinct()
        val unknown = skipped.isNotEmpty()
        return when {
            !report.reachedEnd -> RepairScanStateEntry(cursor = report.cursor, passHadUnknown = unknown, restarts = restarts, skipped = skipped.joinToString("\n"))
            !unknown -> RepairScanStateEntry(completedAt = nowMs, restarts = restarts)
            restarts < MAX_RESTARTS -> RepairScanStateEntry(restarts = restarts + 1)
            else -> RepairScanStateEntry(completedAt = nowMs, passHadUnknown = true, restarts = restarts, skipped = skipped.joinToString("\n"))
        }
    }

    /** The always-on line for a scan that completed with rows it never could read: counts per reason, never a name. Null otherwise. */
    fun skippedLine(state: RepairScanStateEntry): SafeLine? {
        if (state.completedAt == null || state.skipped.isEmpty()) return null
        val reasons = state.skipped.split('\n').filter { it.isNotEmpty() }.groupingBy { it.substringBefore('\t') }.eachCount()
        // The three reasons our own code writes, each by name; a reason from a state this version did not write is counted as one
        // `unlisted` group (never copied), and read after the three.
        val known = listOf(REASON_NOT_QUEUED to RepairLines.RP_SCAN_SKIP_NOT_QUEUED, REASON_TIMEOUT to RepairLines.RP_SCAN_SKIP_TIMEOUT, REASON_UNREADABLE to RepairLines.RP_SCAN_SKIP_UNREADABLE)
        val items = known.mapNotNull { (key, template) -> reasons[key]?.let { Arg.line(SafeLine.of(template, Arg.count(it))) } }
        val unlisted = reasons.filterKeys { key -> known.none { it.first == key } }.values.sum()
        val all = if (unlisted > 0) items + Arg.line(SafeLine.of(RepairLines.RP_SCAN_SKIP_UNLISTED, Arg.count(unlisted))) else items
        return SafeLine.of(RepairLines.RP_SCAN_SKIPPED, Arg.count(state.restarts), Arg.count(reasons.values.sum()), Arg.list(all, ListSep.SPACE))
    }
}
