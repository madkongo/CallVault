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
import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RepairPendingEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.SidecarFolderIo
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.data.userdata.UserOrigin
import com.baba.callvault.data.userdata.UserRead
import com.baba.callvault.data.userdata.UserSidecar
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.io.File

/**
 * The user's side of 2.5.1 originals (G02-E2; design §5c, §5e): what the Home card shows, and each tap. Every destructive action is a
 * tap by the user, acts on the STORED identity of exactly the copies it names, and is refused when anything is unknown.
 */
object RepairOriginals {

    enum class Kind { FAILED, KEPT_BOTH, UNVERIFIED, PARTIAL, CONFIRMED }

    /** One card row. [hasCopies]: the unplayable original's copies are still tracked, so "Delete the unplayable original" is offered. */
    data class Row(val originalName: String, val kind: Kind, val repairedName: String?, val hasCopies: Boolean)

    private fun dao(context: Context) = RecordingDatabase.get(context).repairDao()

    /** The card's rows: failed repairs, data that could not be moved, and repaired originals still unconfirmed or still present. */
    suspend fun state(context: Context): List<Row> {
        val dao = dao(context)
        val failed = dao.allPending().mapNotNull { e ->
            when {
                e.state == RepairPendingEntry.FAILED_PREFIX + OriginalRepairRunner.REKEY -> Row(e.originalName, Kind.KEPT_BOTH, null, false)
                e.state.startsWith(RepairPendingEntry.FAILED_PREFIX) -> Row(e.originalName, Kind.FAILED, null, false)
                else -> null
            }
        }
        val repaired = dao.allSuperseded().mapNotNull { s ->
            val copies = s.originalLocalUri != null || s.originalDriveUri != null
            if (s.confirmed && !copies) return@mapNotNull null
            val kind = when { s.confirmed -> Kind.CONFIRMED; s.partial -> Kind.PARTIAL; else -> Kind.UNVERIFIED }
            Row(s.originalName, kind, s.repairedName, copies)
        }
        return failed + repaired
    }

    /** The runner's lock key for [name]: the card's actions and the worker never act on one original at the same time. */
    internal fun lockFile(context: Context, name: String): File = OriginalRepairRunner.lockFileIn(workDir(context), name)

    fun workDir(context: Context): File = File(File(context.filesDir, ClockChangeLog.DIR), OriginalRepairRunner.DIR)

    @LegacyAlwaysOnLine
    private suspend inline fun locked(context: Context, name: String, what: String, block: () -> Boolean): Boolean {
        val key = lockFile(context, name)
        if (!RepairLocks.tryLock(key)) {
            CallEndLog.record(context, "repair: ${CallEndLog.safeName(name)} busy (a repair holds it); \"$what\" not done, try again shortly")
            return false
        }
        return try { block() } finally { RepairLocks.unlock(key) }
    }

    /** "Try again" on a failed repair: the attempts start over and it is pending again. */
    @LegacyAlwaysOnLine
    suspend fun tryAgain(context: Context, name: String): Boolean = locked(context, name, "try again") {
        val e = dao(context).findPending(name) ?: return@locked false
        if (!e.state.startsWith(RepairPendingEntry.FAILED_PREFIX) || e.state == RepairPendingEntry.FAILED_PREFIX + OriginalRepairRunner.REKEY) return@locked false
        val ok = runCatchingSuspend { dao(context).upsertPending(e.copy(state = RepairPendingEntry.PENDING, attempts = 0, stops = 0, callCancels = 0, repairId = null)) }.isSuccess
        if (ok) CutOffRepairWorker.kick(context)
        ok
    }

    /** "OK" on a repair whose data could not be moved: the row leaves the card, and the original is never queued again. */
    @LegacyAlwaysOnLine
    suspend fun keptBothSeen(context: Context, name: String): Boolean = locked(context, name, "ok") {
        val e = dao(context).findPending(name) ?: return@locked false
        if (e.state != RepairPendingEntry.FAILED_PREFIX + OriginalRepairRunner.REKEY) return@locked false
        runCatchingSuspend { dao(context).upsertPending(e.copy(state = RepairPendingEntry.KEPT_BOTH)) }.isSuccess
    }

    /** "Sounds right" (D17, D5): the user listened to the repaired copy. Deletes nothing; the card then offers the original's delete. */
    @LegacyAlwaysOnLine
    suspend fun soundsRight(context: Context, name: String): Boolean = locked(context, name, "sounds right") {
        val ok = runCatchingSuspend { dao(context).confirm(name) }.getOrDefault(0) > 0
        if (ok) CallEndLog.record(context, "repair: ${CallEndLog.safeName(name)} the user confirmed the repaired copy; the original stays until deleted")
        ok
    }

    /**
     * "Delete the unplayable original" (design §5c): [RecordingDeleter.deleteCopies] on the STORED URIs, each only while the catalog
     * row still holds that URI at that size, never by name. Refused while the original's name still holds any user data, or that
     * cannot be read, because G01's last-copy cascade would take it (the move put everything under the repaired name). A copy that
     * survives stays on the card.
     */
    @LegacyAlwaysOnLine
    suspend fun deleteOriginal(context: Context, name: String): Boolean = locked(context, name, "delete the original") {
        val safe = CallEndLog.safeName(name)
        val dao = dao(context)
        val sup = runCatchingSuspend { dao.findSuperseded(name) }.getOrNull() ?: return@locked false
        if (runCatchingSuspend { dao.findPending(name) }.getOrNull()?.state == RepairPendingEntry.PENDING) {
            CallEndLog.record(context, "repair: $safe the repair is still finishing; the original was not deleted, try again shortly")
            return@locked false
        }
        val rows = userDataRows(context, name)
        if (rows == null || rows > 0) {
            CallEndLog.record(context, "repair: $safe the original's name ${if (rows == null) "could not be checked for" else "still holds"} user data; not deleted, nothing changed")
            return@locked false
        }
        val row = runCatchingSuspend { RecordingDatabase.get(context).recordingDao().findByName(name) }.getOrElse { return@locked false }
        val local = sup.originalLocalUri?.takeIf { row?.localUri == it && row.localSizeBytes == sup.originalLocalSize }
        val drive = sup.originalDriveUri?.takeIf { row?.driveUri == it && row.driveSizeBytes == sup.originalDriveSize }
        // A stored copy the catalog no longer holds at that identity is not ours to delete: it is no longer tracked here.
        val stale = listOfNotNull(sup.originalLocalUri.takeIf { local == null }, sup.originalDriveUri.takeIf { drive == null })
        val targets = listOfNotNull(local, drive)
        val outcome = if (targets.isEmpty()) null else RecordingDeleter.deleteCopies(context, targets.map(Uri::parse))
        val survivors = outcome?.survivors?.map { it.uri.toString() }?.toSet().orEmpty()
        val failed = outcome?.failed == true
        val keepLocal = local != null && (failed || local in survivors)
        val keepDrive = drive != null && (failed || drive in survivors)
        val next = sup.copy(
            originalLocalUri = if (keepLocal) sup.originalLocalUri else null, originalLocalSize = if (keepLocal) sup.originalLocalSize else null,
            originalDriveUri = if (keepDrive) sup.originalDriveUri else null, originalDriveSize = if (keepDrive) sup.originalDriveSize else null,
        )
        // The mark stays while the original's catalog row exists, so the library keeps it hidden; once no copy is tracked the user has
        // dealt with it (confirmed), and the mark goes when the row is gone too.
        val settled = !keepLocal && !keepDrive
        val rowLeft = runCatchingSuspend { RecordingDatabase.get(context).recordingDao().findByName(name) }.getOrElse { row }
        runCatchingSuspend {
            if (settled && rowLeft == null) dao.deleteSuperseded(name) else dao.upsertSuperseded(if (settled) next.copy(confirmed = true) else next)
        }
        CallEndLog.record(
            context,
            "repair: $safe the user deleted the unplayable original: ${targets.size - (if (keepLocal) 1 else 0) - (if (keepDrive) 1 else 0)} " +
                "of ${targets.size} copies gone, ${stale.size} no longer tracked at their stored identity; the repaired recording keeps its data",
        )
        settled
    }

    /** The player's check (design §5c): this document is an MP4 cut off before its index. Bounded; unknown is false (no button). */
    fun cutOffCheck(context: Context, uri: String): Boolean = OriginalsIo.headerCheck(context, uri) == RepairScan.Check.CUT_OFF

    /**
     * The delete guard's count (review E2-1): every row G01's `userRowsFor` counts under [name], EXCEPT a `transcripts` row in state
     * FAILED with no segments. That row is a failed attempt holding no text the user could lose; a FAILED row WITH segments, and every
     * other row, is user data. 0 with no database; null when it cannot be read.
     */
    suspend fun userDataRows(context: Context, name: String): Int? {
        if (!TranscriptDatabase.exists(context)) return 0
        return runCatchingSuspend {
            val db = TranscriptDatabase.get(context)
            val all = db.rekeyDao().userRowsFor(name)
            val t = db.transcriptDao().findTranscript(name)
            val failedEmpty = t?.state == com.baba.callvault.data.transcripts.db.TranscriptState.FAILED && db.transcriptDao().segmentsFor(name).isEmpty()
            if (failedEmpty) all - 1 else all
        }.getOrNull()
    }

    /**
     * After the data move (review E2-1): a FAILED transcript with no text that moved to the repaired copy is put back to queued, so the
     * copy that now plays transcribes like any other. A FAILED row with text is left as it is. True when done or nothing to do; false
     * when it cannot be read or written (the step is tried again).
     */
    suspend fun resetFailedTranscript(context: Context, name: String): Boolean {
        if (!TranscriptDatabase.exists(context)) return true
        return runCatchingSuspend {
            val dao = TranscriptDatabase.get(context).transcriptDao()
            val t = dao.findTranscript(name)
            if (t?.state == com.baba.callvault.data.transcripts.db.TranscriptState.FAILED && dao.segmentsFor(name).isEmpty()) {
                dao.requeue(name, System.currentTimeMillis())
            }
            true
        }.getOrDefault(false)
    }

    /** Rows of user data under [name]: 0 with no database, null when it cannot be read. */
    suspend fun dataRows(context: Context, name: String): Int? {
        if (!TranscriptDatabase.exists(context)) return 0
        return runCatchingSuspend { TranscriptDatabase.get(context).rekeyDao().userRowsFor(name) }.getOrNull()
    }

    /**
     * The player's "Repair it" (design §5c): queues the recording the user tried to open. The tap is the consent to read a document
     * that is not on this device; the copy into private storage is bounded and runs after the space check, in the worker.
     */
    suspend fun enqueueFromPlayer(context: Context, name: String, uri: String, now: Long = System.currentTimeMillis()): Boolean {
        val safe = CallEndLog.safeName(name)
        val db = RecordingDatabase.get(context)
        val row = runCatchingSuspend { db.recordingDao().findByName(name) }.getOrNull() ?: return false
        val size = when (uri) {
            row.localUri -> row.localSizeBytes
            row.driveUri -> row.driveSizeBytes
            else -> null
        } ?: run {
            CallEndLog.record(context, "repair: $safe the tapped copy is not the catalogued one (or has no known size); not queued")
            return false
        }
        val merged = runCatchingSuspend { db.mergePartDao().allMergedNames().toSet() + setOfNotNull(db.mergePartDao().mergedNameContaining(name)?.let { name }) }.getOrNull() ?: return false
        val superseded = com.baba.callvault.data.recordings.SupersededOriginals.namesOrNull(context) ?: return false
        if (RepairScan.excluded(name, merged, superseded, emptySet())) return false
        val existing = runCatchingSuspend { db.repairDao().findPending(name) }.getOrNull()
        val ok = when {
            existing == null -> runCatchingSuspend {
                db.repairDao().insertPendingIfAbsent(RepairPendingEntry(name, uri, size, now, userAsked = true))
            }.isSuccess
            existing.state.startsWith(RepairPendingEntry.FAILED_PREFIX) && existing.state != RepairPendingEntry.FAILED_PREFIX + OriginalRepairRunner.REKEY ->
                runCatchingSuspend { db.repairDao().upsertPending(existing.copy(state = RepairPendingEntry.PENDING, attempts = 0, stops = 0, callCancels = 0, repairId = null, localUri = uri, localSize = size, userAsked = true)) }.isSuccess
            else -> existing.state == RepairPendingEntry.PENDING
        }
        if (ok) {
            CallEndLog.record(context, "repair: $safe queued for repair at the user's tap in the player")
            CutOffRepairWorker.kick(context)
        }
        return ok
    }

    /**
     * Writes `superseded_by` into the original's user sidecar in every folder that holds the original (design §5c step 6, r2 L2),
     * under the name lock every writer of that `.json` takes. True when every folder was done. A file from a newer schema, or torn,
     * is never written over (logged, and counted as done: the Room mark still hides the original).
     */
    @LegacyAlwaysOnLine
    suspend fun markSidecar(context: Context, original: String, repaired: String, io: SidecarFolderIo = UserSidecar.ioFactory(context)): Boolean =
        UserSidecar.withNameLock(original) {
            val prefs = AppPreferences(context)
            val jsonName = MetadataSidecar.sidecarNameFor(original)
            var ok = true
            for (folder in listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri())) {
                val listing = io.list(folder)
                if (listing == null) { ok = false; continue }
                val at = listing.names.indexOf(jsonName)
                if (at < 0 && original !in listing.names) continue // nothing of the original in this folder
                val existing = if (at >= 0) io.read(listing.uris[at]) else null
                if (at >= 0 && existing == null) { ok = false; continue } // unreadable now: never written blind
                if (existing != null && (UserBlockFormat.read(existing) as? UserRead.Present)?.block?.supersededBy == repaired) continue
                val text = UserBlockFormat.withSupersededBy(existing, repaired, System.currentTimeMillis(), UserOrigin.id(context))
                if (text == null) {
                    CallEndLog.record(context, "repair: the original's sidecar is from a newer version or cannot be parsed; it is left as it is")
                    continue
                }
                if (io.put(folder, jsonName, if (at >= 0) listing.uris[at] else null, text) == null) ok = false
            }
            ok
        }
}
