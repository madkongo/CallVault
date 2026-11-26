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
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.utils.AppLogger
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

    enum class CopyKind { DEVICE, DRIVE }

    data class CopyPlace(val kind: CopyKind, val uri: Uri)

    /**
     * @param deleted at least one file went.
     * @param survivors the copies that are still there; empty means every copy asked for is gone.
     */
    data class DeleteOutcome(val deleted: Boolean, val survivors: List<CopyPlace>, val failed: Boolean = false) {
        val isComplete: Boolean get() = survivors.isEmpty() && !failed

        /** This outcome with [earlier]'s survivors kept: two deletes in a row must not hide the first one's dialog (round 2, Kotlin L5). */
        fun mergedWith(earlier: DeleteOutcome?): DeleteOutcome =
            if (earlier == null) this
            else DeleteOutcome(deleted || earlier.deleted, (earlier.survivors + survivors).distinctBy { it.uri.toString() }, failed || earlier.failed)
    }

    /** One delete at a time; the app-start drain waits for a user's delete and the other way round (round 2, Kotlin L4). */
    private val deleteLock = Mutex()

    /** Deletes every copy of [items] in every configured folder, the way a whole-recording delete always did, per copy. */
    suspend fun deleteRecordings(context: Context, items: List<RecordingItem>): DeleteOutcome =
        withContext(Dispatchers.IO + NonCancellable) {
            if (items.isEmpty()) return@withContext DeleteOutcome(false, emptyList())
            // The pairs come from the items themselves: a screen's URI belongs to its own name, whatever the catalog holds.
            deleteByNames(context, items.map { it.displayName }.distinct(), items.map { it.displayName to it.uri })
        }

    /** Deletes only the files at [uris] (one copy each: the Device or the Drive copy of a recording, or a retry). */
    suspend fun deleteCopies(context: Context, uris: List<Uri>): DeleteOutcome =
        withContext(Dispatchers.IO + NonCancellable) {
            if (uris.isEmpty()) return@withContext DeleteOutcome(false, emptyList())
            val survivors = mutableListOf<CopyPlace>()
            val orphaned = ArrayList<String>()
            var deleted = false
            // A retry is a user's delete too: its names are on the pending list while it runs (round 2, L7).
            val dao = RecordingDatabase.get(context).recordingDao()
            val names = uris.distinct().mapNotNull { runCatchingSuspend { dao.findByUri(it.toString())?.displayName }.getOrNull() }.distinct()
            runCatchingSuspend { RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(names.map { PendingUserDeleteEntry(it, System.currentTimeMillis()) }) }
            for (uri in uris.distinct()) {
                val outcome = RecordingsRepository.deleteOne(context, uri, RecordingsRepository.copyLabelOf(context, uri))
                if (outcome.isGone()) {
                    deleted = deleted || outcome == DeleteLog.Outcome.DELETED
                    // The data goes only if this was the recording's last copy (removeCopyByUri says so).
                    RecordingCatalog.removeCopyByUri(context, uri, CascadeReason.USER_DELETE)?.let { orphaned += it }
                } else {
                    AppLogger.w(TAG, "A copy survives: the provider refused the delete; its row and data are kept")
                    survivors += CopyPlace(kindOf(context, uri), uri)
                }
            }
            RecordingSidecars.deleteOrphanedFor(context, orphaned)
            // Cleared only for the names that are gone for good; one with a surviving copy stays pending (the drain retries it).
            val surviving = survivors.mapNotNull { s -> runCatchingSuspend { dao.findByUri(s.uri.toString())?.displayName }.getOrNull() }.toSet()
            runCatchingSuspend { RecordingDatabase.get(context).pendingUserDeleteDao().clear(names.filter { it !in surviving }) }
            DeleteOutcome(deleted, survivors)
        }

    private fun DeleteLog.Outcome.isGone() = this == DeleteLog.Outcome.DELETED || this == DeleteLog.Outcome.ABSENT

    private fun kindOf(context: Context, uri: Uri) =
        if (RecordingsRepository.copyLabelOf(context, uri) == DeleteLog.DRIVE) CopyKind.DRIVE else CopyKind.DEVICE

    private suspend fun deleteByNames(context: Context, names: List<String>, knownCopies: List<Pair<String, Uri>>): DeleteOutcome =
        deleteLock.withLock {
            val db = RecordingDatabase.get(context)
            // On record first (#258). If the record cannot be written the delete still runs: the user asked for it.
            runCatchingSuspend { db.pendingUserDeleteDao().insertAll(names.map { PendingUserDeleteEntry(it, System.currentTimeMillis()) }) }
                .onFailure { AppLogger.w(TAG, "Could not record the delete before it ran: ${it.javaClass.simpleName}") }
            val completed = ArrayList<String>()
            // The whole body is guarded: an exception must not crash the caller's scope, skip the spinner's end or clear the record.
            val outcome = runCatchingSuspend { deleteBody(context, db, names, knownCopies, completed) }.getOrElse {
                AppLogger.w(TAG, "A delete failed part-way: ${it.javaClass.simpleName}")
                DeleteOutcome(deleted = completed.isNotEmpty(), survivors = emptyList(), failed = true)
            }
            // The tap's record goes only for a name whose cascade COMPLETED. A name with a surviving copy, or one that failed, stays
            // pending so the rescan and the drain finish it.
            runCatchingSuspend { db.pendingUserDeleteDao().clear(completed) }
                .onFailure { AppLogger.w(TAG, "Could not clear the pending deletes: ${it.javaClass.simpleName}") }
            outcome
        }

    private suspend fun deleteBody(
        context: Context, db: RecordingDatabase, names: List<String>, knownCopies: List<Pair<String, Uri>>, completed: MutableList<String>,
    ): DeleteOutcome {
        val prefs = AppPreferences(context)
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
            val listing = runCatchingSuspend { SafHelper.listChildren(context, folder) }.getOrNull() ?: continue
            listings += listing
            listing.names.forEachIndexed { i, n -> if (n in wanted) copies.putIfAbsent(keyOf(listing.uris[i]), n to listing.uris[i]) }
        }
        // 2. Delete each copy; only a copy PROVEN gone is crossed off.
        val survivors = mutableListOf<CopyPlace>()
        val survivingNames = HashSet<String>()
        var deleted = false
        for ((name, uri) in copies.values) {
            val outcome = RecordingsRepository.deleteOne(context, uri, RecordingsRepository.copyLabelOf(context, uri))
            if (outcome.isGone()) {
                deleted = deleted || outcome == DeleteLog.Outcome.DELETED
                // The row loses this copy only; its data stays until the last one is gone.
                RecordingCatalog.removeCopyByUri(context, uri, reason = null)
            } else {
                survivors += CopyPlace(kindOf(context, uri), uri)
                survivingNames += name
            }
        }
        // 3. A recording with no copy left goes for good: row, data (USER_DELETE), and its sidecars in one batch.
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

    /** A copy's identity: the document, not the URI text (a row's URI and a folder listing's name the same file differently). */
    private fun keyOf(uri: Uri): String =
        runCatching { "${uri.authority}|${DocumentsContract.getDocumentId(uri)}" }.getOrDefault(uri.toString())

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
        val recent = pending.filter { now - it.createdMs <= PENDING_MAX_AGE_MS }.map { it.displayName }
        val stale = pending.map { it.displayName } - recent.toSet()
        if (stale.isNotEmpty()) runCatchingSuspend { dao.clear(stale) }
        if (recent.isNotEmpty()) deleteByNames(context, recent, emptyList())
        return recent.size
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
