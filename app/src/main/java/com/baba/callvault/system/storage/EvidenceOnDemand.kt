/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.core.net.toUri
import com.baba.callvault.data.recordings.db.DriveCheckBackoffEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * Evidence on demand (G16-C round 5, H1): when retention or the size cap would remove a phone copy whose Drive copy has no strong
 * evidence (a row from before the evidence existed, or evidence downgraded by a change), ONE copy proof (MSG_VERIFY per PROOF_MODE) is
 * made in that same run. VERIFIED records PROOF evidence with the size and lastModified; the caller then runs its usual same-run check.
 *
 * - Unmetered, validated network only (CopyProof); without one nothing is attempted and nothing is counted as failed.
 * - At most [MAX_PROOFS] files and [MAX_BYTES] per run, oldest first; the rest wait for the next run.
 * - A proof that answers anything but VERIFIED is a FAILURE: the name goes into [failed] (the only source of the retention notice; a name waiting in back-off stays in it) and
 *   backs off per file (1, 2, 4 … days, at most 30; Q35: never given up, retried while the call is still a candidate).
 */
internal class EvidenceOnDemand(private val context: Context, private val stillThere: DriveStillThere, private val now: Long) {
    val failed = HashSet<String>()
    var proven = 0
        private set
    private var attempts = 0
    private var bytes = 0L

    private fun journal(line: SafeLine) = DriveCopyJournal.record(context, line)

    /** Whether [entry] is a row this pass would try to prove (Both/Drive, a listed copy of the device size, no strong evidence). */
    fun needsProof(entry: RecordingEntry): Boolean {
        val local = entry.localSizeBytes ?: return false
        return entry.localUri != null && entry.driveUri != null && entry.driveGoneFirstAt == null && local > 0L &&
            entry.driveSizeBytes == local && !DriveEvidence.isStrong(entry)
    }

    /** Tries to prove each of [candidates] (oldest first) within the bounds. Returns how many were proven. */
    suspend fun proveAll(candidates: List<RecordingEntry>): Int {
        val dao = RecordingDatabase.get(context).driveCheckBackoffDao()
        val waiting = runCatchingSuspend { dao.all(KIND).associateBy { it.displayName } }.getOrNull() ?: return 0
        var overBudget = 0
        var failedNow = 0 // proofs that failed in THIS run (the log line); [failed] also holds names still waiting in back-off
        val toProve = candidates.filter(::needsProof).sortedBy { it.lastModified }
        // Every call still waiting after a failed proof stays named by the notice, whatever the loop below reaches this run (the 20-proof
        // limit, the byte budget, no unmetered network): it must not clear and come back (lows row 112).
        toProve.filter { (waiting[it.displayName]?.nextAt ?: 0L) > now }.forEach { failed += it.displayName }
        for (e in toProve) {
            if (attempts >= MAX_PROOFS) break
            val sz = e.localSizeBytes ?: 0L
            // Over what is left of the budget: skipped, never a stop, so smaller calls still get proven (round 5b). One call larger than
            // the whole budget is proven alone when it is the first one this run reaches.
            if (bytes + sz > MAX_BYTES && !(attempts == 0 && sz > MAX_BYTES)) { overBudget++; continue }
            if ((waiting[e.displayName]?.nextAt ?: 0L) > now) continue // already counted as failed above
            val outcome = CopyProof.verify(context, stillThere.copier(), e.displayName, e.localUri!!.toUri(), e.localSizeBytes!!, e.driveUri!!.toUri(), ::journal)
            if (outcome.notRun) break // no unmetered network: nothing is attempted this run, nothing is a failure
            attempts++
            bytes += e.localSizeBytes
            if (outcome.verified) {
                DriveEvidence.record(context, e.displayName, e.driveUri.toUri(), e.localSizeBytes, DriveEvidence.PROOF, providerMtime = outcome.mtime)
                runCatchingSuspend { dao.delete(e.displayName, KIND) }
                proven++
            } else {
                failed += e.displayName
                failedNow++
                val count = (waiting[e.displayName]?.unknownCount ?: 0) + 1
                runCatchingSuspend { dao.upsert(DriveCheckBackoffEntry(e.displayName, KIND, count, now + backoffMs(count))) }
            }
        }
        if (attempts > 0 || overBudget > 0) {
            UsbDebuggingEvents.record(context, SafeLine.of(DriveLines.ON_DEMAND_PROOFS, Arg.count(attempts), Arg.count(proven), Arg.count(failedNow), Arg.count(overBudget)))
        }
        return proven
    }

    companion object {
        const val KIND = "RETENTION_PROOF"
        const val MAX_PROOFS = 20
        const val MAX_BYTES = 500L * 1024 * 1024
        private const val DAY_MS = 24 * 60 * 60_000L
        private const val MAX_BACKOFF_MS = 30 * DAY_MS

        fun backoffMs(count: Int): Long = minOf(DAY_MS shl (count - 1).coerceIn(0, 5), MAX_BACKOFF_MS)
    }
}
