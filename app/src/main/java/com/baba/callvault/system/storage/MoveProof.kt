/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.recordings.DrivePresencePass
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.DriveCheckBackoffEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.DriveCopyProtocol.ProofMode
import com.baba.callvault.system.storage.DriveCopyProtocol.Verify
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine

/**
 * T4 of G16 §4.3 (#294, M1-M3): finishing a Drive-only move. A device copy listed in Drive with an equal size is removed only when
 *  - its first equal sighting (`driveSeenEqualAt`) is at least [SIGHTING_AGE_MS] old, AND
 *  - this run's proof in the copier ([DriveCopyProtocol.MSG_VERIFY]) answers VERIFIED, AND
 *  - right before the delete, the device document still has the size and time the key was computed from, AND no call is active,
 *    AND no transcription asked for since the skip list was read still needs it ([AfterCallPending.pendingNow], G10-F r2).
 * The delete is the copy path's exact code (C50): stamp the Drive copy, delete, then clear the local link.
 *
 * Shared by the sweep (Daily/Weekly) and the catch-up (Immediate + Drive-only). At most [MAX_MOVE_PROOFS_PER_RUN] proofs, oldest
 * sighting first, within [PROOF_BUDGET_MS]; each proof's timeout is capped at the budget left (r4 L2). Proofs need an unmetered,
 * validated network (L9). A stop, the budget or the cap leaves the rest UNKNOWN, uncounted; a timeout or an unknown answer counts
 * towards the `PROOF` back-off ([DrivePresencePass.backoffNextAt]); a definite answer clears it.
 */
internal class MoveProof @LegacyAlwaysOnLine constructor(
    private val context: Context,
    private val copier: DriveCopier,
    private val now: () -> Long,
    private val inCall: () -> Boolean,
    private val stopped: () -> Boolean,
    private val journal: (String) -> Unit,
    private val network: () -> DrivePresencePass.Network = { DrivePresencePass.Network.read(context) },
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val mode: ProofMode = DriveCopyProtocol.PROOF_MODE,
    private val device: DeviceSide = RealDevice(context),
    /** G16 §5.3: the sweep's gap log, ticked once per proof. Observation only: a throw from it is swallowed and changes nothing. */
    private val tick: (String) -> Unit = {},
) {

    /** A device copy that a listing showed in Drive with an equal size. [seenAt] is its stored first sighting (null: none yet). */
    data class Candidate(
        val name: String, val deviceUri: Uri, val deviceSize: Long, val deviceMtime: Long,
        val driveUri: Uri, val driveSize: Long, val seenAt: Long?,
    )

    data class Report(
        val proofs: Int = 0, val moved: Int = 0, val different: Int = 0, val unknown: Int = 0, val backoff: Int = 0,
        val postponed: Boolean = false, val stoppedBy: String? = null, val gone: List<Candidate> = emptyList(),
    ) {
        fun line() = "move proofs=$proofs moved=$moved different=$different gone=${gone.size} unknown=$unknown backoff=$backoff" +
            (if (postponed) " move_proof=postponed" else "") + (stoppedBy?.let { " stopped=$it" } ?: "")
    }

    /** The app's side of a proof: the device file's key, its size and time now, and the delete (a test replaces it). */
    interface DeviceSide {
        fun key(uri: Uri, size: Long, mode: ProofMode): String?
        fun reRead(uri: Uri): Pair<Long, Long>?
        fun delete(uri: Uri, name: String): Boolean
    }

    private val backoffDao get() = RecordingDatabase.get(context).driveCheckBackoffDao()

    /**
     * Runs T4 over [candidates] (already filtered by the skip list). [onFirstProof] is called once, before the first proof (the caller's
     * foreground notification, also when there were no uploads, M3).
     */
    suspend fun run(candidates: List<Candidate>, onFirstProof: suspend () -> Unit = {}): Report {
        val at = now()
        val ripe = candidates.filter { it.seenAt != null && it.seenAt <= at && at - it.seenAt >= SIGHTING_AGE_MS }
        if (ripe.isEmpty()) return Report()
        val net = network()
        if (!(net.validated && net.unmetered)) return Report(postponed = true).also { journal("move_proof=postponed: no unmetered validated network; ${ripe.size} device cop(ies) kept") }
        val waiting = runCatchingSuspend { backoffDao.all(KIND).associateBy { it.displayName } }.getOrNull()
            ?: return Report(stoppedBy = "backoff_unreadable").also { journal("move proofs not run: the back-off table could not be read") }
        val (held, ready) = ripe.partition { (waiting[it.name]?.nextAt ?: 0L) > at }
        var r = Report(backoff = held.size)
        val start = elapsed()
        for (c in ready.sortedBy { it.seenAt }.take(MAX_MOVE_PROOFS_PER_RUN)) {
            // Observation only (Q36): no exit, no state; a throw from the gap log is swallowed here, before anything is decided.
            runCatchingSuspend { tick("proof") }
            if (stopped()) { r = r.copy(stoppedBy = "stop"); break }
            val left = PROOF_BUDGET_MS - (elapsed() - start)
            if (left <= 0L) { r = r.copy(stoppedBy = "budget"); break }
            if (inCall()) { r = r.copy(stoppedBy = "call"); break }
            if (r.proofs == 0) onFirstProof()
            r = r.copy(proofs = r.proofs + 1)
            val safe = CallEndLog.safeName(c.name)
            val key = runCatchingSuspend { device.key(c.deviceUri, c.deviceSize, mode) }.getOrNull()
            if (key == null) {
                journal("move proof $safe: UNKNOWN (the device file could not be read) mode=$mode")
                countUnknown(c.name); r = r.copy(unknown = r.unknown + 1); continue
            }
            val timeout = minOf(if (mode == ProofMode.STREAMED) STREAMED_TIMEOUT_MS else CloudCopyPolicy.fileTimeoutMs(c.deviceSize), left)
            val outcome = copier.call(DriveCopyProtocol.MSG_VERIFY, DriveCopyProtocol.verifyRequest(DriveCopyProtocol.VerifyRequest(c.driveUri, c.deviceSize, key, mode)), timeout)
            if (outcome is DriveCopyClient.Outcome.Stopped || stopped()) { r = r.copy(stoppedBy = "stop"); break }
            val reply = (outcome as? DriveCopyClient.Outcome.Reply)?.let { DriveCopyProtocol.readVerifyReply(it.data) }
            val answer = reply?.answer ?: Verify.UNKNOWN
            journal(
                "move proof $safe: $answer${if (reply?.unseekable == true) " (unseekable)" else ""}" +
                    (if (reply == null) " (${outcome.javaClass.simpleName})" else "") +
                    " bytes_read=${reply?.bytesRead ?: 0} ms=${reply?.ms ?: timeout} mode=$mode",
            )
            when (answer) {
                Verify.VERIFIED -> {
                    if (inCall()) { r = r.copy(stoppedBy = "call"); break } // Q13: re-checked right before each delete
                    // G10-F r2 (G-M3): the skip list was read once, before the walk; a transcription asked for since (a tap, a held run
                    // released) still needs the device copy. Pending now, or unknown, keeps it this run; a throw is unknown.
                    val stillNeeded = runCatchingSuspend { AfterCallPendingSeam.binding.pendingNow(context, c.name, now()) }.getOrDefault(true)
                    if (stillNeeded) {
                        journal("move proof $safe: a transcription still needs it; kept")
                        continue
                    }
                    val now2 = runCatchingSuspend { device.reRead(c.deviceUri) }.getOrNull()
                    if (now2 == null || now2.first != c.deviceSize || now2.second != c.deviceMtime) {
                        journal("move proof $safe: the device file changed or could not be re-read before the delete; kept")
                        countUnknown(c.name); r = r.copy(unknown = r.unknown + 1); continue
                    }
                    clearBackoff(c.name)
                    RecordingCatalog.markDrive(context, c.name, c.driveUri, c.driveSize, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
                    DriveEvidence.record(context, c.name, c.driveUri, c.deviceSize, DriveEvidence.PROOF, providerMtime = CopyProof.statMtime(copier, c.driveUri))
                    val deleted = device.delete(c.deviceUri, c.name)
                    RecordingCatalog.markDrive(context, c.name, c.driveUri, c.driveSize, deleteLocalAfter = deleted, origin = RecordingOrigin.DRIVE_SEEN)
                    val hours = (at - c.seenAt!!) / HOUR_MS
                    journal(
                        if (deleted) "device copy of $safe removed: the Drive app holds an identical copy, first seen $hours h ago"
                        else "device copy of $safe KEPT: the provider refused the delete",
                    )
                    if (deleted) r = r.copy(moved = r.moved + 1)
                }
                Verify.DIFFERENT -> {
                    journal("Drive copy of $safe differs from the device file; device copy kept")
                    clearBackoff(c.name); clearSighting(c.name)
                    r = r.copy(different = r.different + 1)
                }
                Verify.GONE -> {
                    clearBackoff(c.name); clearSighting(c.name)
                    r = r.copy(gone = r.gone + c)
                }
                Verify.UNKNOWN -> { countUnknown(c.name); r = r.copy(unknown = r.unknown + 1) }
            }
        }
        journal(r.line())
        return r
    }

    private suspend fun countUnknown(name: String) {
        runCatchingSuspend {
            val count = (backoffDao.find(name, KIND)?.unknownCount ?: 0) + 1
            backoffDao.upsert(DriveCheckBackoffEntry(name, KIND, count, DrivePresencePass.backoffNextAt(count, now())))
        }
    }

    private suspend fun clearBackoff(name: String) { runCatchingSuspend { backoffDao.delete(name, KIND) } }

    private suspend fun clearSighting(name: String) { runCatchingSuspend { RecordingDatabase.get(context).recordingDao().clearSeenEqual(listOf(name)) } }

    /** The real device side: the key from a local read, the size and time from one query, the delete through SAF. */
    class RealDevice(private val context: Context) : DeviceSide {
        override fun key(uri: Uri, size: Long, mode: ProofMode): String? = when (mode) {
            ProofMode.STREAMED -> FileFingerprint.of(context, uri, size, 0L)?.contentKey()
            ProofMode.DOWNLOADED -> context.contentResolver.openInputStream(uri)?.use { MoveProofReader.wholeHash(it).first }
        }

        override fun reRead(uri: Uri): Pair<Long, Long>? =
            context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
                if (!c.moveToFirst() || c.isNull(0) || c.isNull(1)) null else c.getLong(0) to c.getLong(1)
            }

        override fun delete(uri: Uri, name: String): Boolean =
            SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, uri), "the device copy of '$name'")
    }

    companion object {
        /** The `kind` of the proof's back-off rows in `drive_check_backoff` (G16-B's table). */
        const val KIND = "PROOF"
        const val MAX_MOVE_PROOFS_PER_RUN = 10
        const val PROOF_BUDGET_MS = 5 * 60_000L
        const val STREAMED_TIMEOUT_MS = 30_000L
        private const val HOUR_MS = 60 * 60_000L

        /** The two sightings must be at least a day apart (M1a): Drive gets a day to upload what it holds locally. */
        const val SIGHTING_AGE_MS = 24 * HOUR_MS
    }
}
