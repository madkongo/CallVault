/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.recordings

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.PendingUserDeleteEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What the user's delete does, with the bookkeeping per COPY (BabApps #431, #188 part 3, N2-064).
 *
 * A copy the provider refused to delete is a survivor: the recording's row, transcript, notes, star and tags STAY, and the
 * outcome says which copy is left so the screen can offer a retry. The data goes ([CascadeReason.USER_DELETE]) only when the
 * LAST copy is gone. Before this, one refused Drive copy still dropped the row and cascaded the data, leaving a file nobody
 * could see or search.
 *
 * Every name is written to the pending-delete list first (#258), so a process death halfway leaves "the user deleted this" on
 * record: the next rescan completes it as a user delete instead of reading the vanished file as lost and parking its data.
 * Sidecars of every recording whose last copy went are removed in ONE pass over the batch (N2-121). The whole thing runs
 * non-cancellable: leaving the screen cannot stop it halfway.
 */
object RecordingDeleter {

    private const val TAG = "CV:Deleter"
    const val DRAIN_WORK = "cv_user_delete"

    /** A pending delete older than this is dropped, not finished: the user's tap was long ago and the world has moved. */
    private const val PENDING_MAX_AGE_MS = 24L * 60 * 60 * 1000

    /** How long the delete waits for one folder listing: listChildren's own wait for a loading folder plus one query's bound. */
    private const val LISTING_BOUND_MS = com.baba.callvault.system.storage.CloudCopyPolicy.LIST_LOADING_WAIT_MS + com.baba.callvault.system.storage.DocumentProbe.QUERY_TIMEOUT_MS

    enum class CopyKind { DEVICE, DRIVE }

    /**
     * [unknown]: the provider could not say whether the copy is there (not refused): the dialog says it will be finished later.
     * [folderUnreadable]: a device copy whose own folder cannot be listed (BabApps #557); also [unknown] (its record stays for the
     * drain), and the dialog offers to choose the folder again instead of Retry.
     */
    data class CopyPlace(val kind: CopyKind, val uri: Uri, val unknown: Boolean = false, val folderUnreadable: Boolean = false)

    /** The survivor entry for a copy that was not proven gone. */
    private fun survivor(context: Context, uri: Uri, outcome: DeleteLog.Outcome) =
        CopyPlace(kindOf(context, uri), uri, unknown = outcome.keepsPending(), folderUnreadable = outcome == DeleteLog.Outcome.FOLDER_UNREADABLE)

    /** A copy that was neither deleted nor refused: its pending record stays so the drain (or a re-grant) asks again. */
    private fun DeleteLog.Outcome.keepsPending() = this == DeleteLog.Outcome.UNKNOWN || this == DeleteLog.Outcome.FOLDER_UNREADABLE

    /**
     * @param deleted at least one file went.
     * @param survivors the copies that are still there; empty means every copy asked for is gone.
     */
    data class DeleteOutcome(val deleted: Boolean, val survivors: List<CopyPlace>, val failed: Boolean = false, val held: List<String> = emptyList()) {
        /** [held]: names a merge or un-merge was working on, which were therefore not touched (BabApps #582); the others went on. Not a failure. */
        val isComplete: Boolean get() = survivors.isEmpty() && !failed && held.isEmpty()

        /** This outcome with [earlier]'s survivors kept: two deletes in a row must not hide the first one's dialog (round 2, Kotlin L5). */
        fun mergedWith(earlier: DeleteOutcome?): DeleteOutcome =
            if (earlier == null) this
            else DeleteOutcome(deleted || earlier.deleted, (earlier.survivors + survivors).distinctBy { it.uri.toString() }, failed || earlier.failed, (earlier.held + held).distinct())
    }

    /** One delete at a time; the app-start drain waits for a user's delete and the other way round (round 2, Kotlin L4). */
    private val deleteLock = Mutex()

    /**
     * Runs [block] holding the one delete lock (#539 F18): the trash's trash, restore and empty steps run under it, so a trash and a
     * delete never interleave. NOT re-entrant: [block] must not call [deleteRecordings] or [deleteCopies] (they take the lock).
     */
    internal suspend fun <T> withDeleteLock(block: suspend () -> T): T = deleteLock.withLock { block() }

    /** Whether a delete holds the lock now. For the test that proves the after-call withdraw runs after it is released. */
    internal suspend fun <T> withLockDeadline(waitMs: Long, block: suspend () -> T): T? {
        var acquired = false
        try {
            kotlinx.coroutines.withTimeoutOrNull(waitMs) {
                deleteLock.lock()
                acquired = true
            } ?: return null
            return block()
        } finally {
            if (acquired) deleteLock.unlock()
        }
    }

    internal val isBusy: Boolean get() = deleteLock.isLocked

    /**
     * Deletes every copy of [items] in every configured folder, the way a whole-recording delete always did, per copy.
     * [stillWanted], when given, is asked INSIDE the delete lock, right before anything is touched: false (or a throw) deletes nothing
     * and the outcome reads as failed. The after-call question uses it so an answer that lands while the delete waits for the lock wins.
     */
    suspend fun deleteRecordings(context: Context, items: List<RecordingItem>, stillWanted: (() -> Boolean)? = null): DeleteOutcome =
        withContext(Dispatchers.IO + NonCancellable) {
            if (items.isEmpty()) return@withContext DeleteOutcome(false, emptyList())
            // The pairs come from the items themselves: a screen's URI belongs to its own name, whatever the catalog holds.
            deleteByNames(context, items.map { it.displayName }.distinct(), items.map { it.displayName to it.uri }, stillWanted)
        }

    /** The outcome of a delete whose [deleteRecordings]/[deleteCopies] precondition said no: nothing was touched. */
    private val NOT_WANTED = DeleteOutcome(deleted = false, survivors = emptyList(), failed = true)

    /** Only the after-call question sets a precondition (the trash, which does too, names itself). */
    private fun askedBy(stillWanted: (() -> Boolean)?) = if (stillWanted == null) DeletedBy.USER else DeletedBy.AFTER_CALL

    /** Asks [stillWanted] under the lock; a throw is UNKNOWN, which deletes nothing. */
    private fun isStillWanted(stillWanted: (() -> Boolean)?): Boolean =
        stillWanted == null || runCatching(stillWanted).onFailure { AppLogger.w(TAG, "A delete precondition failed: ${it.javaClass.simpleName}") }.getOrDefault(false)

    /**
     * Deletes only the files at [uris] (one copy each: the Device or the Drive copy of a recording, or a retry). The tap's record
     * names THESE copies and nothing wider, so an interrupted or refused single-copy delete is never finished as a whole-call
     * delete; the user's data goes only with the LAST copy. Guarded and serialised exactly like the name path.
     */
    suspend fun deleteCopies(context: Context, uris: List<Uri>, recordPending: Boolean = true, stillWanted: (() -> Boolean)? = null, by: DeletedBy = askedBy(stillWanted)): DeleteOutcome =
        withContext(Dispatchers.IO + NonCancellable) {
            if (uris.isEmpty()) return@withContext DeleteOutcome(false, emptyList())
            val marks = RunMarks()
            val outcome = deleteLock.withLock {
                if (!isStillWanted(stillWanted)) NOT_WANTED else deleteCopiesLocked(context, uris.distinct(), marks, recordPending)
            }
            // After the lock is released (Q8): the withdraw does no provider I/O, but it must never hold up the next delete.
            withdrawAfter(context, marks)
            if (outcome !== NOT_WANTED) PermanentDeleteLog.ran(context, by, whole = false, uris.distinct().size, outcome, marks)
            outcome
        }

    private suspend fun deleteCopiesLocked(context: Context, uris: List<Uri>, marks: RunMarks, recordPending: Boolean = true): DeleteOutcome {
        val db = RecordingDatabase.get(context)
        // Which recording each copy belongs to, read BEFORE anything is deleted.
        val found = uris.mapNotNull { u -> runCatchingSuspend { db.recordingDao().findByUri(u.toString()) }.getOrNull()?.let { it to u } }
        val byName = found.groupBy({ it.first.displayName }, { it.second })
        // A call a merge or un-merge holds is not touched, and no record of this delete is written (see deleteByNames).
        // BabApps #582 D13: split, as deleteByNames does: a held owner's copies are untouched and listed; the other copies go on. An owner
        // whose hold cannot be read (UNKNOWN) is untouched too, and the outcome says failed, never "held" (T25).
        val verdicts = byName.keys.associateWith { com.baba.callvault.data.merge.MergeGuard.verdict(context, it, com.baba.callvault.data.merge.MergeGuard.Act.DELETE) }
        val heldNames = verdicts.filterValues { it == com.baba.callvault.data.merge.MergeGuard.Verdict.HELD }.keys.toList()
        val unknownNames0 = verdicts.filterValues { it == com.baba.callvault.data.merge.MergeGuard.Verdict.UNKNOWN }.keys
        if (heldNames.isNotEmpty() || unknownNames0.isNotEmpty()) {
            com.baba.callvault.data.merge.MergeGuard.noteHeld(context, com.baba.callvault.data.merge.MergeGuard.Act.DELETE)
            val kept = byName.filterKeys { it in heldNames || it in unknownNames0 }.values.flatten().toSet()
            val rest = uris.filterNot { it in kept }
            val base = if (rest.isEmpty()) DeleteOutcome(deleted = false, survivors = emptyList()) else deleteCopiesLocked(context, rest, marks, recordPending)
            return base.copy(held = (base.held + heldNames).distinct(), failed = base.failed || unknownNames0.isNotEmpty())
        }
        markHeldDeleteStarted(context, byName.keys) // N2-083: the user's intent, on record before any copy is touched
        tombstoneHeld(context, byName.keys, found.map { it.first.displayName to it.second }, marks)
        // A delete nobody asked for (the unanswered timeout's Drive copy) writes no record: it is never retried later (BabApps #548).
        found.takeIf { recordPending }.orEmpty().groupBy({ it.first.displayName }, { (row, u) -> PendingCopy.line(u.toString(), PendingCopy.sizeOf(row, u.toString()), row.lastModified) }).forEach { (name, lines) ->
            runCatchingSuspend { recordPending(db, name, lines) }
                .onFailure { AppLogger.w(TAG, "Could not record the delete before it ran: ${it.javaClass.simpleName}") }
        }
        val told = ArrayList<String>() // names whose copies were all dealt with and the user got the answer
        val unknownNames = HashSet<String>() // a copy the provider could not answer for: its record stays for the drain
        // Row 49: copies whose handling is finished (refused, or gone AND catalog clean-up done). Outside the guarded block so a failure part-way keeps them.
        val settled = HashSet<String>()
        val check = DeviceCopyCheck(context) // BabApps #557: a device copy deleted outside the app is GONE only with two proofs
        val outcome = runCatchingSuspend {
            val survivors = mutableListOf<CopyPlace>()
            val orphaned = ArrayList<String>()
            var deleted = false
            for (uri in uris) {
                val owner = found.firstOrNull { it.second == uri }?.first?.displayName
                val result = RecordingsRepository.deleteOne(context, uri, RecordingsRepository.copyLabelOf(context, uri), check, owner)
                if (result.isGone()) {
                    deleted = deleted || result == DeleteLog.Outcome.DELETED
                    if (result == DeleteLog.Outcome.DELETED && owner != null) marks.deleted(owner, keyOf(uri))
                    // The data goes only if this was the recording's last copy (removeCopyByUri says so).
                    RecordingCatalog.removeCopyByUri(context, uri, CascadeReason.USER_DELETE)?.let { orphaned += it }
                    settled += uri.toString() // only now: a failed catalog clean-up leaves the line for the drain to finish
                } else {
                    AppLogger.w(TAG, "A copy survives: the provider refused or could not answer; its row and data are kept")
                    survivors += survivor(context, uri, result)
                    if (!result.keepsPending()) settled += uri.toString() // refused: the dialog calls it kept
                    if (result.keepsPending()) owner?.let { unknownNames += it } else owner?.let { marks.survived += it }
                }
            }
            RecordingSidecars.deleteOrphanedFor(context, orphaned)
            marks.completed += orphaned
            told += byName.keys - unknownNames
            DeleteOutcome(deleted, survivors)
        }.getOrElse {
            AppLogger.w(TAG, "A copy delete failed part-way: ${it.javaClass.simpleName}")
            DeleteOutcome(deleted = false, survivors = emptyList(), failed = true)
        }
        check.flush() // after the guarded block, so a failure part-way still writes the kept copies' lines
        // The record goes once the user has had the answer (done, or the dialog with the survivors); a failure leaves it for the drain.
        runCatchingSuspend { db.pendingUserDeleteDao().clear(told) }
            .onFailure { AppLogger.w(TAG, "Could not clear the pending deletes: ${it.javaClass.simpleName}") }
        // Row 49: a name that stays pending (a copy was unreachable, or the run failed) keeps only the copies not yet answered.
        (byName.keys - told.toSet()).forEach { narrowPending(context, db, it, settled) }
        return outcome
    }

    /**
     * One copy named in a pending delete: its URI AND the size it had when the user chose it. A drain acts on it only while the catalog
     * still has a row at that URI with that size, so a NEW file that took the same path is never deleted (round 4, L1). A line without
     * a size (an older record) is not acted on.
     */
    internal data class PendingCopy(val uri: String, val size: Long?, val modified: Long? = null) {
        /** Whether the catalog [row] is still the file the user chose: same size, and (when the line carries one) same last-modified. */
        fun matches(row: com.baba.callvault.data.recordings.db.RecordingEntry): Boolean =
            size != null && sizeOf(row, uri) == size && (modified == null || row.lastModified == modified)

        companion object {
            /**
             * "uri TAB size:modified". The second field stays ONE field that an older build cannot parse as a number, so after a
             * downgrade it reads size = null: such a line is never covered and never acted on (safe), where a line with an extra
             * column would read as no line and widen the scope to the whole recording. No Room version change.
             */
            fun line(uri: String, size: Long?, modified: Long? = null): String =
                if (modified == null) "$uri\t${size ?: ""}" else "$uri\t${size ?: ""}:$modified"

            fun sizeOf(row: com.baba.callvault.data.recordings.db.RecordingEntry, uri: String): Long? =
                if (row.localUri == uri) row.localSizeBytes else row.driveSizeBytes

            /** Null for a line with no identity. A line without ":modified" is an older record: size only. */
            fun parse(line: String): PendingCopy? {
                val parts = line.split('\t')
                if (parts.size != 2) return null
                val id = parts[1]
                if (!id.contains(':')) return PendingCopy(parts[0], id.toLongOrNull())
                val modified = id.substringAfter(':').toLongOrNull() ?: return PendingCopy(parts[0], null)
                return PendingCopy(parts[0], id.substringBefore(':').toLongOrNull(), modified)
            }
        }
    }

    /** Writes (or widens) the tap's record: [copies] empty means the whole recording, and a whole-recording record is never narrowed. */
    private suspend fun recordPending(db: RecordingDatabase, name: String, copies: List<String>) {
        val dao = db.pendingUserDeleteDao()
        val existing = dao.find(name)
        val scope = when {
            copies.isEmpty() -> ""
            existing != null && existing.copyUris.isEmpty() -> ""
            else -> (existing?.copyUris?.split('\n').orEmpty().filter { it.isNotEmpty() } + copies).distinct().joinToString("\n")
        }
        dao.insertAll(listOf(PendingUserDeleteEntry(name, System.currentTimeMillis(), scope)))
    }

    /**
     * Row 49 (BabApps #528, FIX2-L2): drops from [name]'s narrow pending record every copy in [settled] (the provider answered: gone or
     * refused), so the next start retries only the copy that was unreachable and never one the dialog called "kept". A whole-recording
     * record is never narrowed; a line that cannot be read stays. If nothing is left the record is cleared. A failure leaves the record
     * as it was (the old behaviour) and is logged always-on.
     */
    private suspend fun narrowPending(context: Context, db: RecordingDatabase, name: String, settled: Set<String>) {
        if (settled.isEmpty()) return
        runCatchingSuspend { db.pendingUserDeleteDao().dropSettled(name, settled) // one transaction: a concurrent tap's write is never overwritten
        }.onFailure {
            AppLogger.w(TAG, "Could not narrow the pending delete: ${it.javaClass.simpleName}")
            UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.DELETE_PENDING_NOT_NARROWED, Arg.cls(it)))
        }
    }

    private fun DeleteLog.Outcome.isGone() = this == DeleteLog.Outcome.DELETED || this == DeleteLog.Outcome.ABSENT

    private fun kindOf(context: Context, uri: Uri) =
        if (RecordingsRepository.copyLabelOf(context, uri) == DeleteLog.DRIVE) CopyKind.DRIVE else CopyKind.DEVICE

    private suspend fun deleteByNames(
        context: Context, names: List<String>, knownCopies: List<Pair<String, Uri>>, stillWanted: (() -> Boolean)? = null, by: DeletedBy = askedBy(stillWanted),
    ): DeleteOutcome {
        val marks = RunMarks()
        val outcome = deleteLock.withLock {
            if (!isStillWanted(stillWanted)) NOT_WANTED
            else {
                // A call a merge or un-merge holds is not deleted now: nothing is recorded for it, so nothing finishes it behind that run's back.
                // The others go on; the outcome names the held ones, which is not a failure.
                // An unreadable hold (UNKNOWN) keeps the name too, and is told as a failure, not as "held" (BabApps #582 T25).
                val verdicts = names.associateWith { com.baba.callvault.data.merge.MergeGuard.verdict(context, it, com.baba.callvault.data.merge.MergeGuard.Act.DELETE) }
                val held = verdicts.filterValues { it == com.baba.callvault.data.merge.MergeGuard.Verdict.HELD }.keys
                val unknown = verdicts.filterValues { it == com.baba.callvault.data.merge.MergeGuard.Verdict.UNKNOWN }.keys
                if (held.isNotEmpty() || unknown.isNotEmpty()) com.baba.callvault.data.merge.MergeGuard.noteHeld(context, com.baba.callvault.data.merge.MergeGuard.Act.DELETE)
                val rest = names.filter { it !in held && it !in unknown }
                val base = if (rest.isEmpty()) DeleteOutcome(deleted = false, survivors = emptyList())
                else deleteByNamesLocked(context, rest, knownCopies.filter { it.first in rest }, marks)
                base.copy(held = held.toList(), failed = base.failed || unknown.isNotEmpty())
            }
        }
        // After the lock is released (Q8); see deleteCopies.
        withdrawAfter(context, marks)
        if (outcome !== NOT_WANTED) PermanentDeleteLog.ran(context, by, whole = true, names.size, outcome, marks)
        return outcome
    }

    private suspend fun deleteByNamesLocked(context: Context, names: List<String>, knownCopies: List<Pair<String, Uri>>, marks: RunMarks): DeleteOutcome =
        run {
            val db = RecordingDatabase.get(context)
            markHeldDeleteStarted(context, names) // N2-083: the user's intent, on record before any copy is touched
            tombstoneHeld(context, names, knownCopies, marks)
            // On record first (#258). If the record cannot be written the delete still runs: the user asked for it.
            names.forEach { n ->
                runCatchingSuspend { recordPending(db, n, emptyList()) }
                    .onFailure { AppLogger.w(TAG, "Could not record the delete before it ran: ${it.javaClass.simpleName}") }
            }
            val completed = ArrayList<String>()
            val reported = ArrayList<String>()
            // The whole body is guarded: an exception must not crash the caller's scope, skip the spinner's end or clear the record.
            val outcome = runCatchingSuspend { deleteBody(context, db, names, knownCopies, completed, reported, marks) }.getOrElse {
                AppLogger.w(TAG, "A delete failed part-way: ${it.javaClass.simpleName}")
                DeleteOutcome(deleted = completed.isNotEmpty(), survivors = emptyList(), failed = true)
            }
            // The tap's record goes once the user has had the answer: a name whose cascade COMPLETED, or one the dialog reported with a
            // surviving copy (finishing that silently at the next start would contradict "kept"; Retry is a new tap). A name that
            // failed part-way stays pending so the rescan and the drain finish it.
            runCatchingSuspend { db.pendingUserDeleteDao().clear(completed + reported) }
                .onFailure { AppLogger.w(TAG, "Could not clear the pending deletes: ${it.javaClass.simpleName}") }
            marks.completed += completed
            marks.survived += reported
            outcome
        }

    private suspend fun deleteBody(
        context: Context, db: RecordingDatabase, names: List<String>, knownCopies: List<Pair<String, Uri>>, completed: MutableList<String>,
        reported: MutableList<String>, marks: RunMarks,
    ): DeleteOutcome {
        val prefs = AppPreferences(context)
        val check = DeviceCopyCheck(context) // BabApps #557: a device copy deleted outside the app is GONE only with two proofs
        // 1. Every copy: the rows' own, the exact files the screen holds, and any same-named audio in the folders.
        // Keyed by the document, not the URI text: the row's URI and the folder listing's name the same file differently.
        val copies = LinkedHashMap<String, Pair<String, Uri>>() // document key -> (name, uri)
        val rows = names.mapNotNull { n -> runCatchingSuspend { db.recordingDao().findByName(n) }.getOrNull() }
        rows.forEach { row -> listOfNotNull(row.localUri, row.driveUri).forEach { raw -> Uri.parse(raw).let { copies.putIfAbsent(keyOf(it), row.displayName to it) } } }
        val wanted = names.toSet()
        knownCopies.forEach { (n, u) -> copies.putIfAbsent(keyOf(u), n to u) }
        // Each folder is listed ONCE for the whole batch; the same listings later tell which sidecars to remove (N2-121).
        val listings = mutableListOf<com.baba.callvault.system.storage.DriveCopyProtocol.Listing>()
        for (folder in listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri())) {
            // Bounded (round 2): a hung provider must not hold the delete lock. The bound covers listChildren's own wait for a folder
            // that is still loading; a timeout is "not listed", so only the same-named extras and sidecars of that folder are skipped.
            val listing = when (val r = com.baba.callvault.system.storage.DocumentProbe.bounded(context, folder.authority.orEmpty(), LISTING_BOUND_MS) { SafHelper.listChildren(context, folder) }) {
                is com.baba.callvault.system.storage.DocumentProbe.Bounded.Value -> r.value
                is com.baba.callvault.system.storage.DocumentProbe.Bounded.Failed -> null
            } ?: continue
            listings += listing
            if (folder == prefs.getRecordingFolderUri()) check.seed(folder, listing.names) // the device copies' check reuses it
            listing.names.forEachIndexed { i, n -> if (n in wanted) copies.putIfAbsent(keyOf(listing.uris[i]), n to listing.uris[i]) }
        }
        // 2. Delete each copy; only a copy PROVEN gone is crossed off.
        val survivors = mutableListOf<CopyPlace>()
        val survivingNames = HashSet<String>()
        val unknownNames = HashSet<String>()
        var deleted = false
        try {
            for ((name, uri) in copies.values) {
                val outcome = RecordingsRepository.deleteOne(context, uri, RecordingsRepository.copyLabelOf(context, uri), check, name)
                if (outcome.isGone()) {
                    deleted = deleted || outcome == DeleteLog.Outcome.DELETED
                    if (outcome == DeleteLog.Outcome.DELETED) marks.deleted(name, keyOf(uri))
                    // The row loses this copy only; its data stays until the last one is gone.
                    RecordingCatalog.removeCopyByUri(context, uri, reason = null)
                } else {
                    survivors += survivor(context, uri, outcome)
                    survivingNames += name
                    if (outcome.keepsPending()) unknownNames += name
                }
            }
        } finally {
            check.flush() // the always-on lines for kept copies are written even when the loop fails part-way
        }
        // 3. A recording with no copy left goes for good: row, data (USER_DELETE), and its sidecars in one batch.
        reported += survivingNames - unknownNames // an UNKNOWN copy keeps its record so the drain asks again
        val finished = names.filter { it !in survivingNames }
        var cascadeFailed = false
        for (n in finished) {
            runCatchingSuspend { RecordingCatalog.removeName(context, n, CascadeReason.USER_DELETE) }
                .onSuccess { completed += n }
                .onFailure { cascadeFailed = true; AppLogger.w(TAG, "The data of a deleted call could not be removed: ${it.javaClass.simpleName}") }
        }
        RecordingSidecars.deleteOrphanedIn(context, listings, completed)
        if (survivors.isNotEmpty()) AppLogger.w(TAG, "${survivors.size} copy(ies) could not be deleted; kept with their data")
        return DeleteOutcome(deleted, survivors, failed = cascadeFailed)
    }

    /**
     * What one delete run did, per name, for the after-call withdraw and the note writer (N2-083, §2.1 M5): the document keys
     * whose copy got [DeleteLog.Outcome.DELETED] (`doc.delete()` returned true; ABSENT does not count, it rests on `exists()`),
     * the names whose cascade COMPLETED, and the names the user was told survive.
     */
    internal class RunMarks {
        val deletedKeys = HashMap<String, MutableSet<String>>()
        val completed = LinkedHashSet<String>()
        val survived = LinkedHashSet<String>()
        /** Held names whose not-yet-started upload is cancelled once the delete lock is released (the cancel can block on WorkManager). */
        val cancelCopies = LinkedHashSet<String>()
        fun deleted(name: String, key: String) { deletedKeys.getOrPut(name) { HashSet() } += key }
    }

    /**
     * Identity of every recording whose cascade completed in THIS process: name to the document keys of the copies deleted
     * (R2-M3). Read by [com.baba.callvault.data.UserWrites] to drop a queued note write for a recording the user just deleted.
     * It never overrides a recording that exists now: presence read from the catalog or the transcript table wins.
     */
    private val completedThisProcess = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    /** The document keys deleted with [name]'s completed cascade in this process, or null when there was none. */
    fun completedThisProcess(name: String): Set<String>? = completedThisProcess[name]

    /** Records the run, then hands the after-call hold the names it may withdraw. Called with the deleter's lock released. */
    private fun withdrawAfter(context: Context, marks: RunMarks) {
        cancelHeldCopies(context, marks)
        marks.completed.forEach { n -> completedThisProcess.merge(n, marks.deletedKeys[n].orEmpty()) { a, b -> a + b } }
        runCatching { withdrawer(context, marks.completed.associateWith { marks.deletedKeys[it].orEmpty() }, marks.survived - marks.completed) }
            .onFailure { AppLogger.w(TAG, "Could not settle the after-call questions of deleted calls: ${it.javaClass.simpleName}") }
    }

    /** The after-call withdraw. A seam for tests; always [AfterCallDecision.withdrawDeleted] in the app. */
    @androidx.annotation.VisibleForTesting
    internal var withdrawer: (Context, Map<String, Set<String>>, Set<String>) -> Unit = { context, done, survived ->
        AfterCallDecision.withdrawDeleted(context, done, survived)
    }

    /** Marks every held name in [names] as "the user started a delete" (one prefs commit each, no provider I/O). */
    private fun markHeldDeleteStarted(context: Context, names: Collection<String>) {
        val held = AfterCallDecisions.pendingNames(context)
        names.filter { it in held }.forEach { AfterCallDecisions.setUserDeleteStarted(context, it, started = true) }
    }

    /**
     * A held call that is deleted may have its upload running or queued (it is backed up at call end): write its tombstone BEFORE any
     * copy is touched, and cancel a copy that has not started. The upload's own finish deletes what lands after this (BabApps #548, M5).
     * A failed write is logged, the delete goes on (it is the user's answer), and the worker then keeps and stamps the copy so it
     * is visible, never an invisible orphan.
     */
    private fun tombstoneHeld(context: Context, names: Collection<String>, copies: List<Pair<String, Uri>>, marks: RunMarks) {
        val held = AfterCallDecisions.pendingNamesOrNull(context) ?: names.toSet() // unreadable: write for every name (fail closed)
        names.filter { it in held }.forEach { name ->
            val device = copies.firstOrNull { it.first == name && !isDriveUri(context, it.second) }?.second
            val size = device?.let { runCatching { SafHelper.fileSize(context, it) }.getOrDefault(0L) } ?: 0L
            val source = if (device != null && size > 0L) UploadTombstones.Source(keyOf(device), size) else null
            if (!UploadTombstones.write(context, name, source)) {
                com.baba.callvault.system.diagnostics.CallEndLog.record(context, SafeLine.of(CallLines.UPLOAD_TOMBSTONE_FAILED, Arg.recording(name)))
            }
            marks.cancelCopies += name
        }
    }

    /** Cancels the not-yet-started uploads of the held calls just deleted. After the lock is released: each cancel waits on WorkManager. */
    private fun cancelHeldCopies(context: Context, marks: RunMarks) {
        marks.cancelCopies.forEach { name ->
            runCatching {
                copyCanceller(context, name)
                copyCanceller(context, com.baba.callvault.system.interop.MetadataSidecar.sidecarNameFor(name))
            }
        }
    }

    /** Cancels one copy that has not started. A seam so a test can see that it runs with the delete lock released. */
    @androidx.annotation.VisibleForTesting
    internal var copyCanceller: (Context, String) -> Unit = { context, name ->
        com.baba.callvault.system.storage.StorageRouter.cancelCopyIfNotStarted(context, name)
    }

    private fun isDriveUri(context: Context, uri: Uri) = RecordingsRepository.copyLabelOf(context, uri) == DeleteLog.DRIVE

    /** A copy's identity: the document, not the URI text (a row's URI and a folder listing's name the same file differently). */
    fun keyOf(uri: Uri): String =
        runCatching { "${uri.authority}|${DocumentsContract.getDocumentId(uri)}" }.getOrDefault(uri.toString())

    /**
     * What each pending delete covers, by document key: the chosen copies with the identity stored for each. An EMPTY map means "the
     * whole recording" and is produced only by a row with no copy lines. A narrow row whose lines all fail to parse maps to a marker
     * that matches no document, so it covers NOTHING (never the whole recording).
     */
    internal suspend fun pendingScopes(context: Context): Map<String, Map<String, PendingCopy>> =
        runCatchingSuspend {
            RecordingDatabase.get(context).pendingUserDeleteDao().all().associate { row ->
                val lines = row.copyUris.split('\n').filter { it.isNotEmpty() }
                val parsed = lines.mapNotNull { PendingCopy.parse(it) }.associateBy { keyOf(Uri.parse(it.uri)) }
                row.displayName to if (lines.isNotEmpty() && parsed.isEmpty()) mapOf(NO_COPY_KEY to PendingCopy("", null)) else parsed
            }
        }.getOrDefault(emptyMap())

    private const val NO_COPY_KEY = ""

    /**
     * Whether a pending delete's [scope] covers the copy at [uri] of the catalog [row]: an empty scope is the whole recording; a narrow
     * one covers a copy only when the row is still the file the user chose (same document, size AND last-modified).
     */
    internal fun covers(scope: Map<String, PendingCopy>, uri: String, row: com.baba.callvault.data.recordings.db.RecordingEntry): Boolean =
        scope.isEmpty() || scope[keyOf(Uri.parse(uri))]?.takeIf { it.uri.isNotEmpty() }?.let { copy ->
            copy.size != null && PendingCopy.sizeOf(row, uri) == copy.size && (copy.modified == null || row.lastModified == copy.modified)
        } == true

    /** Whether [name] has a pending user-delete row; null when the table could not be read (never "no row"). */
    suspend fun isPending(context: Context, name: String): Boolean? =
        runCatchingSuspend { RecordingDatabase.get(context).pendingUserDeleteDao().find(name) != null }.getOrNull()

    /** Names the user deleted whose clean-up did not finish (a process death), for the rescan and the drain. */
    suspend fun pendingNames(context: Context): Set<String> =
        runCatchingSuspend { RecordingDatabase.get(context).pendingUserDeleteDao().names().toSet() }.getOrDefault(emptySet())

    /**
     * Finishes what a process death interrupted: a pending name with no copy left is completed as a user delete (data,
     * sidecars); one with copies left and a recent tap is deleted again; an old one is just dropped.
     */
    suspend fun drain(context: Context, now: Long = System.currentTimeMillis()): Int {
        val dao = RecordingDatabase.get(context).pendingUserDeleteDao()
        val pending = runCatchingSuspend { dao.all() }.getOrDefault(emptyList())
        if (pending.isEmpty()) return 0
        val recent = pending.filter { now - it.createdMs <= PENDING_MAX_AGE_MS }
        // A narrow record carries the identity of each copy (URI, size, last-modified) and is checked against the catalog before
        // anything is touched, so its age does not matter: the promise "will finish deleting" holds until it is kept (lows row 48).
        // A whole-recording record has no identity to check; after a day it may be a file the user has since put back, so only
        // that one is dropped, and the drop is logged (counts only), never silent.
        // A narrow record whose every line carries the identity (URI, size, last-modified) is checked against the catalog before anything
        // is touched, so its age does not matter. A legacy size-only line and a whole-recording record have no full identity: after a
        // day they may describe a file the user has since put back, so they are dropped, and the drop is logged (counts only), never
        // silent. The proper identity for whole rows is BabApps #513. The drain also runs on every device-folder rescan.
        val staleAll = pending.filter { it !in recent }
        val staleNarrow = staleAll.filter { row -> row.copyUris.isNotEmpty() && row.copyUris.split('\n').filter { it.isNotEmpty() }.all { PendingCopy.parse(it)?.modified != null } }
        val staleDropped = (staleAll - staleNarrow.toSet()).map { it.displayName }
        if (staleDropped.isNotEmpty()) {
            PermanentDeleteLog.dropped(context, staleDropped.size, PermanentDeleteLog.Dropped.TOO_OLD, staleDropped)
            runCatchingSuspend { dao.clear(staleDropped) }.onFailure { AppLogger.w(TAG, "Could not clear stale deletes: ${it.javaClass.simpleName}") }
        }
        if (staleNarrow.isNotEmpty()) AppLogger.w(TAG, "${staleNarrow.size} copy delete(s) older than 24 h are finished against their stored identity")
        // Each row is finished at the scope the user chose: the whole recording, or only the copies written down. Never wider.
        val whole = recent.filter { it.copyUris.isEmpty() }.map { it.displayName }
        if (whole.isNotEmpty()) deleteByNames(context, whole, emptyList(), by = DeletedBy.UNFINISHED)
        (recent + staleNarrow).filter { it.copyUris.isNotEmpty() }.forEach { row -> finishCopies(context, row.displayName, row.copyUris) }
        return recent.size + staleNarrow.size
    }

    /**
     * Finishes a single-copy record. Each copy is checked against the catalog first: the row at its URI must still exist with the size
     * stored in the record. One that does not match is dropped with a log line (counts only) and never acted on.
     */
    private suspend fun finishCopies(context: Context, name: String, copyUris: String) {
        val db = RecordingDatabase.get(context)
        val lines = copyUris.split('\n').filter { it.isNotEmpty() }
        val valid = ArrayList<Uri>()
        var dropped = 0
        for (line in lines) {
            val copy = PendingCopy.parse(line)
            val row = copy?.let { runCatchingSuspend { db.recordingDao().findByUri(it.uri) }.getOrNull() }
            if (copy != null && row != null && copy.matches(row)) valid += Uri.parse(copy.uri) else dropped++
        }
        if (dropped > 0) PermanentDeleteLog.dropped(context, dropped, PermanentDeleteLog.Dropped.NO_LONGER_MATCHES, listOf(name))
        if (valid.isEmpty()) runCatchingSuspend { db.pendingUserDeleteDao().clear(listOf(name)) } else deleteCopies(context, valid, by = DeletedBy.UNFINISHED)
    }

    fun scheduleDrain(context: Context) {
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(DRAIN_WORK, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<UserDeleteWorker>().build())
        }.onFailure { AppLogger.w(TAG, "Could not queue the pending-delete drain: ${it.javaClass.simpleName}") }
    }
}

/** Completes user deletes a process death interrupted (#258). */
class UserDeleteWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        RecordingDeleter.drain(applicationContext)
        return Result.success()
    }
}
