/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.storage.repair

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RepairPendingEntry
import com.baba.callvault.data.recordings.db.RepairScanStateEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The one-time look for 2.5.1's cut-off files (G02-E2; design §5c, E7), queued at every app start but cheap once done: its state is
 * a row in recordings.db (the database it describes). A scan that stopped short (time, files, timeouts, an UNKNOWN row) is not
 * done and runs again at the next start. Found files go to `repair_pending`; the repair worker is kicked when anything is pending.
 */
class RepairScanWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        val db = RecordingDatabase.get(context)
        val dao = db.repairDao()
        val state = runCatchingSuspend { dao.scanState() }.getOrElse {
            CallEndLog.record(context, "scan: the scan's state could not be read; tried at the next start")
            return@withContext Result.success()
        }
        if (state?.completedAt == null) scan(context, db, state)
        val pending = runCatchingSuspend { dao.allPending().any { it.state == RepairPendingEntry.PENDING } }.getOrDefault(false)
        if (pending) CutOffRepairWorker.kick(context)
        Result.success()
    }

    private suspend fun scan(context: Context, db: RecordingDatabase, state: RepairScanStateEntry?) {
        val dao = db.repairDao()
        val rows = RecordingCatalog.allOrNull(context) ?: run {
            CallEndLog.record(context, "scan: the catalog could not be read; tried at the next start")
            return
        }
        val parts = runCatchingSuspend { db.mergePartDao().allMergedNames().toSet() + db.mergePartDao().allPartNames() }.getOrNull()
        val superseded = com.baba.callvault.data.recordings.SupersededOriginals.namesOrNull(context)
        val queued = runCatchingSuspend { dao.allPending().map { it.originalName }.toSet() }.getOrNull()
        if (parts == null || superseded == null || queued == null) {
            CallEndLog.record(context, "scan: the merge, superseded or queue state could not be read; nothing scanned, tried at the next start")
            return
        }
        val report = RepairScan.run(rows, parts, superseded, queued, CaptureClock::elapsedMs, startAfter = state?.cursor) { row ->
            OriginalsIo.headerCheck(context, row.localUri ?: return@run RepairScan.Check.UNKNOWN)
        }
        val now = System.currentTimeMillis()
        var queuedNow = 0
        val unqueuedRows = ArrayList<Pair<String, String>>()
        for (row in report.broken) {
            // A row with no known size cannot be told from another file later: never read as "the one that was found".
            val size = row.localSizeBytes ?: run { unqueuedRows += RepairScan.REASON_NOT_QUEUED to row.displayName; null } ?: continue
            val ok = runCatchingSuspend { dao.insertPendingIfAbsent(RepairPendingEntry(row.displayName, row.localUri!!, size, now)) }.isSuccess
            if (ok) queuedNow++ else unqueuedRows += RepairScan.REASON_NOT_QUEUED to row.displayName
        }
        val unqueued = unqueuedRows.size
        val next = RepairScan.nextState(state, report, unqueuedRows, now)
        CallEndLog.record(
            context,
            report.line() + " queued=$queuedNow not_queued=$unqueued resumed=${state?.cursor != null} " +
                if (next.completedAt != null) "done" else if (next.cursor != null) "continues_next_start" else "new_pass_next_start",
        )
        RepairScan.skippedLine(next)?.let { CallEndLog.record(context, it) }
        runCatchingSuspend { dao.setScanState(next) }
            .onFailure { AppLogger.w(TAG, "Could not store the scan's state: ${it.javaClass.simpleName}") }
    }

    companion object {
        private const val TAG = "CV:RepairScan"
        const val WORK_NAME = "cut_off_repair_scan"

        /** At every app start, off the start path (one minute later). Never throws. */
        fun schedule(context: Context) {
            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    WORK_NAME, ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<RepairScanWorker>().setInitialDelay(1, TimeUnit.MINUTES).build(),
                )
            }.onFailure { AppLogger.w(TAG, "Could not queue the repair scan: ${it.javaClass.simpleName}") }
        }
    }
}
