/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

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
    ) {
        /** This run reached the end of the catalog (in name order). */
        val reachedEnd: Boolean get() = stoppedBy == null
        val complete: Boolean get() = stoppedBy == null && skippedUnknown == 0
        fun line(): String =
            "scan: checked=$checked broken=${broken.size} skipped_cloud=$skippedCloud skipped_unknown=$skippedUnknown" +
                " stopped=${stoppedBy ?: "none"}"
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
                Check.UNKNOWN -> unknown++
                Check.TIMED_OUT -> { unknown++; timeouts++ }
            }
        }
        return Report(checked, broken, cloud, unknown, stopped, cursor)
    }

    /**
     * The scan state after a run (Kotlin review LOW 2). Short of the end: remember the cursor and whether this pass met an UNKNOWN. At
     * the end: complete only when the whole pass was clean; otherwise start a new pass at the next start. [unqueued] counts found rows
     * that could not be queued (they are UNKNOWN too). Pure.
     */
    fun nextState(prev: com.baba.callvault.data.recordings.db.RepairScanStateEntry?, report: Report, unqueued: Int, nowMs: Long): com.baba.callvault.data.recordings.db.RepairScanStateEntry {
        val passUnknown = (prev?.passHadUnknown ?: false) || report.skippedUnknown > 0 || unqueued > 0
        return when {
            !report.reachedEnd -> com.baba.callvault.data.recordings.db.RepairScanStateEntry(completedAt = null, cursor = report.cursor, passHadUnknown = passUnknown)
            passUnknown -> com.baba.callvault.data.recordings.db.RepairScanStateEntry(completedAt = null, cursor = null, passHadUnknown = false)
            else -> com.baba.callvault.data.recordings.db.RepairScanStateEntry(completedAt = nowMs, cursor = null, passHadUnknown = false)
        }
    }
}
