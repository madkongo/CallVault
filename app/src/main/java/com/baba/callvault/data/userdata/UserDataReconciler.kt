/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.ReconcileFolderCheck
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * Applies [ReconcileRules] to recordings the app has just met under a name: the first-run seed, a rescan that catalogues
 * a new file, a re-link after a rename, an attach and the backfill (BabApps #431).
 *
 * **Resumable.** The names to check are a persisted queue: a ledger row with `needsReconcile`. [enqueue] adds to it (seeding and
 * rescans call it), [drain] works through it at most [MAX_READS] sidecar reads at a time and clears a name only once it has been
 * checked; the backfill worker drains until none is left. Nothing is dropped at the cap (round 2, H1). While a name waits, the
 * clean-up protects it ([com.baba.callvault.system.storage.DurableKeep]).
 *
 * Also matches an **orphan sidecar** (no audio of its name) to a new file by size, then content key (rule 5), so a file renamed
 * or moved outside the app keeps its star and tags even when the catalog never saw the old name.
 */
object UserDataReconciler {

    private const val TAG = "CV:UserReconcile"
    const val MAX_READS = 200
    private const val QUEUE_PEEK = 5_000

    data class Report(val adopted: Int, val rewritten: Int, val ignored: Int, val deferred: Int)

    /** Puts [names] on the persisted queue (idempotent). */
    suspend fun enqueue(context: Context, names: Collection<String>) {
        if (names.isEmpty()) return
        val db = TranscriptDatabase.get(context)
        val now = System.currentTimeMillis()
        db.withTransaction {
            names.distinct().forEach {
                db.userSyncDao().enqueueNew(it, now)
                db.userSyncDao().flagReconcile(it)
            }
        }
    }

    /** Queues [names] and works the queue once; what is left waits for the backfill worker. */
    suspend fun reconcile(
        context: Context,
        names: Collection<String>,
        io: SidecarFolderIo = UserSidecar.ioFactory(context),
        maxReads: Int = MAX_READS,
        probe: FolderProbe = SafFolderProbe(context),
    ): Report {
        enqueue(context, names)
        val before = progressMark(context)
        return drain(context, io, maxReads, probe).also {
            // What one pass could not read is carried on by the backfill worker now, not at the next process start. A pass that
            // changed nothing (folder offline, provider loading) must not queue an immediate worker on every rescan: the backfill's
            // own 6 h retry carries it (BabApps lows row 25).
            if (shouldScheduleNow(it.deferred, before, progressMark(context))) UserSidecarBackfill.scheduleNow(context)
        }
    }

    /** An immediate worker only when something was left unread AND this pass changed the queue (equal marks = no progress). */
    internal fun shouldScheduleNow(deferred: Int, before: Triple<Int, Int, Int>, after: Triple<Int, Int, Int>): Boolean =
        deferred > 0 && before != after

    /** True when names still wait to be checked. */
    suspend fun hasPending(context: Context): Boolean =
        TranscriptDatabase.exists(context) && TranscriptDatabase.get(context).userSyncDao().reconcilePendingCount() > 0

    /** What a pass can change: how many names wait and how many folder checks are done. Equal before and after = no progress. */
    suspend fun progressMark(context: Context): Triple<Int, Int, Int> {
        val db = TranscriptDatabase.get(context)
        return Triple(db.userSyncDao().reconcilePendingCount(), db.userSyncDao().dirtyCount(), db.folderStateDao().allChecks().size)
    }

    /**
     * One pass over the queue, at most [maxReads] sidecar reads. The check is kept PER FOLDER ([ReconcileFolderCheck]): a call is
     * checked in a folder once that folder was listed and its sidecar there read (or none was there). It leaves the queue when every
     * CONFIGURED folder has checked it, so an unreachable folder holds back only the calls whose copy or sidecar could be there, never
     * the reachable folder's clean-up (round 4, M1). A timeout, a failed read and a provider that is still loading all mean
     * UNCHECKED. Each folder's reachability is recorded for the "clean-up is paused" notice ([FolderHealth]).
     */
    suspend fun drain(
        context: Context,
        io: SidecarFolderIo = UserSidecar.ioFactory(context),
        maxReads: Int = MAX_READS,
        probe: FolderProbe = SafFolderProbe(context),
        now: Long = System.currentTimeMillis(),
    ): Report {
        if (!TranscriptDatabase.exists(context)) return Report(0, 0, 0, 0)
        val tdb = TranscriptDatabase.get(context)
        val state = tdb.folderStateDao()
        val pending = tdb.userSyncDao().reconcilePending(QUEUE_PEEK)
        if (pending.isEmpty()) {
            state.purgeSettledChecks()
            return Report(0, 0, 0, 0)
        }
        // #539: a call in the trash keeps its data hidden and untouched; its sidecar's block is not applied while it is there (it stays
        // queued, and is applied once it is restored). An unreadable trash is UNKNOWN: this pass does nothing.
        val trash = com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(context) ?: run {
            com.baba.callvault.system.storage.TrashStampGate.unknown(context, com.baba.callvault.system.storage.TrashStampGate.Reader.RECONCILE)
            return Report(0, 0, 0, pending.size)
        }
        val prefs = AppPreferences(context)
        val folders = listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri())
        // One listing per folder for the whole pass. A folder that cannot be listed is UNCHECKED (the keep rule protects the calls whose
        // check it holds open) and its failure is recorded; it never holds back another folder.
        val listings = LinkedHashMap<Uri, Index?>()
        for (f in folders) {
            val listing = io.list(f)
            listings[f] = listing?.let { index(it) }
            runCatchingSuspend { FolderHealth.record(context, f, ok = listing != null, probe = probe, now = now) }
                .onFailure { AppLogger.w(TAG, "Could not record a folder's state: ${it.javaClass.simpleName}") }
        }
        val doneBefore = state.allChecks().groupBy({ it.displayName }, { it.folderUri }).mapValues { it.value.toSet() }
        var adopted = 0
        var rewritten = 0
        var ignored = 0
        var reads = 0
        val newChecks = ArrayList<ReconcileFolderCheck>()
        val finished = ArrayList<String>()
        val lacking = ArrayList<String>()
        var trashedSkipped = 0
        for (name in pending) {
            if (reads >= maxReads) break
            if (trash.holdsName(name)) { trashedSkipped++; continue }
            val jsonName = MetadataSidecar.sidecarNameFor(name)
            val had = doneBefore[name].orEmpty()
            var checkedEverywhere = true
            var sawJson = false
            for ((folder, files) in listings) {
                val key = folder.toString()
                if (key in had) continue
                if (files == null) { checkedEverywhere = false; continue }
                val uri = files.json[jsonName]
                if (uri == null) { newChecks += ReconcileFolderCheck(name, key); continue } // listed, nothing there: checked
                if (reads >= maxReads) { checkedEverywhere = false; continue }
                reads++
                sawJson = true
                val text = io.read(uri)
                if (text == null) { checkedEverywhere = false; continue } // a failed read is UNCHECKED
                val read = UserBlockFormat.read(text)
                // A 2.5.1 original a "(repaired)" copy stands for (G02-E2): its mark comes back from the sidecar, and its old star and tags
                // are not adopted, because everything moved to the repaired copy. A mark that cannot be read is UNCHECKED, never "none".
                when (supersededState(context, name, read)) {
                    Superseded.YES -> { newChecks += ReconcileFolderCheck(name, key); continue }
                    Superseded.UNKNOWN -> { checkedEverywhere = false; continue }
                    Superseded.NO -> Unit
                }
                newChecks += ReconcileFolderCheck(name, key)
                val entry = RecordingDatabase.get(context).recordingDao().findByName(name)
                val fileKey = entry?.fingerprint?.let { FileFingerprint.parse(it)?.contentKey() }
                val db = ReconcileRules.Db(
                    starred = tdb.favouriteDao().isFavourite(name),
                    tags = tdb.tagDao().tagsFor(name).toSet(),
                    ledger = tdb.userSyncDao().find(name),
                )
                val decision = ReconcileRules.decide(read, db, fileKey, UserOrigin.id(context))
                if (apply(context, tdb, name, read, decision)) {
                    if (decision.adoptStar || decision.adoptTags.isNotEmpty()) adopted++
                    if (decision.rewriteSidecar) rewritten++
                }
                if (decision.ignored) ignored++
                // A merge output seeded onto a new phone gets its un-merge manifest back from its own sidecar.
                if (read is UserRead.Present && !decision.ignored) rebuildManifest(context, name, read.block)
            }
            if (checkedEverywhere) {
                finished += name
                // Orphan matching only for a call no folder had a sidecar for, and only when every folder was checked in THIS pass.
                if (!sawJson && had.isEmpty()) lacking += name
            }
        }
        com.baba.callvault.system.storage.TrashStampGate.skipped(context, com.baba.callvault.system.storage.TrashStampGate.Reader.RECONCILE, trashedSkipped)
        if (newChecks.isNotEmpty()) newChecks.chunked(500).forEach { state.insertChecks(it) }
        // Orphans: a sidecar whose audio is not in a folder, for names that had no sidecar of their own. Best effort; the orphan
        // itself stays in its folder (and protects its file by content key) whether or not it is matched now.
        val orphanBudget = (maxReads - reads).coerceAtLeast(0)
        if (lacking.isNotEmpty() && orphanBudget > 0) {
            val working = lacking.toMutableList()
            for ((folder, files) in listings) if (files != null) adoptFromOrphans(context, io, folder, files, working, orphanBudget)
        }
        if (finished.isNotEmpty()) {
            finished.chunked(500).forEach { tdb.userSyncDao().clearReconcile(it) }
            state.purgeSettledChecks()
        }
        if (adopted > 0 || rewritten > 0) {
            // Counts only: no name, tag or number.
            DriveCopyJournal.record(context, SafeLine.of(LibraryLines.USERDATA_ADOPTED, Arg.count(adopted), Arg.count(rewritten), Arg.count(ignored)))
            if (rewritten > 0) UserDataStore.requestWrite(context)
        }
        FolderHealth.refresh(context, now)
        return Report(adopted, rewritten, ignored, pending.size - finished.size)
    }

    private class Index(val json: Map<String, Uri>, val audioBases: Set<String>, val listing: DriveCopyProtocol.Listing)

    private fun index(listing: DriveCopyProtocol.Listing): Index {
        val json = HashMap<String, Uri>()
        val bases = HashSet<String>()
        listing.names.forEachIndexed { i, n ->
            if (n.endsWith(".json", ignoreCase = true)) json[n] = listing.uris[i]
            else if (RecordingsRepository.isAudioName(n)) bases += n.substringBeforeLast('.', n)
        }
        return Index(json, bases, listing)
    }

    private suspend fun apply(context: Context, tdb: TranscriptDatabase, name: String, read: UserRead, d: ReconcileRules.Decision): Boolean {
        if (d.isNoop) return false
        return runCatchingSuspend {
            tdb.withTransaction {
                if (d.adoptStar) tdb.favouriteDao().add(name)
                d.adoptTags.forEach { tdb.tagDao().add(RecordingTagEntry(name, it)) }
                val rev = d.adoptedRev
                if (d.rewriteSidecar) {
                    UserDataStore.bump(tdb, listOf(name))
                } else if (rev != null) {
                    tdb.userSyncDao().adopt(name, (read as? UserRead.Present)?.block?.contentKey, rev, System.currentTimeMillis())
                } else if (d.adoptStar || d.adoptTags.isNotEmpty()) {
                    tdb.userSyncDao().ensure(name, System.currentTimeMillis())
                }
            }
            if (d.adoptStar) AppLogger.i(TAG, "Adopted a star from a sidecar")
            true
        }.onFailure { AppLogger.w(TAG, "Could not apply a sidecar's user data: ${it.javaClass.simpleName}") }.getOrDefault(false)
    }

    /** Rule 5. */
    private suspend fun adoptFromOrphans(
        context: Context, io: SidecarFolderIo, folder: Uri, files: Index, pending: MutableList<String>, budget: Int,
    ) {
        val orphanNames = files.json.keys.filter { n ->
            val b = n.removeSuffix(".json")
            b !in files.audioBases && pending.none { it.substringBeforeLast('.', it) == b }
        }
        if (orphanNames.isEmpty() || pending.isEmpty()) return
        var reads = 0
        val tdb = TranscriptDatabase.get(context)
        val dao = RecordingDatabase.get(context).recordingDao()
        val orphans = mutableListOf<Triple<String, UserBlock, Long?>>()
        for (n in orphanNames) {
            if (reads >= budget) break
            reads++
            val block = (UserBlockFormat.read(io.read(files.json.getValue(n))) as? UserRead.Present)?.block ?: continue
            if (block.isEmpty || block.contentKey == null) continue
            orphans += Triple(n, block, block.contentKey.split(':').getOrNull(1)?.toLongOrNull())
        }
        val iterator = pending.iterator()
        while (iterator.hasNext() && orphans.isNotEmpty()) {
            val name = iterator.next()
            val entry = dao.findByName(name) ?: continue
            val size = entry.localSizeBytes ?: continue
            val bySize = orphans.filter { it.third == size }
            if (bySize.isEmpty()) continue
            val key = entry.fingerprint?.let { FileFingerprint.parse(it)?.contentKey() }
                ?: entry.localUri?.let { FileFingerprint.of(context, Uri.parse(it), size, 0L)?.contentKey() }
                ?: continue
            val match = bySize.singleOrNull { it.second.contentKey == key } ?: continue
            val (orphanName, block, _) = match
            runCatchingSuspend {
                tdb.withTransaction {
                    if (block.starred) tdb.favouriteDao().add(name)
                    block.tags.forEach { tdb.tagDao().add(RecordingTagEntry(name, it)) }
                    tdb.userSyncDao().adopt(name, key, block.rev, System.currentTimeMillis())
                }
                // The file now has its own sidecar name: follow it, so there is one sidecar per recording again.
                if (!io.rename(files.json.getValue(orphanName), MetadataSidecar.sidecarNameFor(name))) {
                    UserDataStore.bump(tdb, listOf(name))
                    UserDataStore.requestWrite(context)
                }
            }.onFailure { AppLogger.w(TAG, "Could not adopt an orphan sidecar: ${it.javaClass.simpleName}") }
            orphans.remove(match)
            iterator.remove()
        }
    }

    /**
     * Whether [name] is a superseded 2.5.1 original (G02-E2, r2 L2): already marked, or its sidecar says `superseded_by` and the repaired
     * copy it names is catalogued, in which case the mark is recreated from the sidecar. With the repaired copy gone, the original is
     * the only record of the call: it is NOT hidden, and its star and tags are adopted as usual.
     */
    private enum class Superseded { YES, NO, UNKNOWN }

    private suspend fun supersededState(context: Context, name: String, read: UserRead): Superseded {
        val dao = RecordingDatabase.get(context).repairDao()
        val marked = runCatchingSuspend { dao.findSuperseded(name) }.getOrElse { return Superseded.UNKNOWN }
        if (marked != null) return Superseded.YES
        val repaired = (read as? UserRead.Present)?.block?.supersededBy ?: return Superseded.NO
        val db = RecordingDatabase.get(context).recordingDao()
        val repairedRow = runCatchingSuspend { db.findByName(repaired) }.getOrElse { return Superseded.UNKNOWN }
        if (repairedRow == null) {
            AppLogger.i(TAG, "A sidecar names a repaired copy that is not in the library; the original stays shown")
            return Superseded.NO
        }
        val row = runCatchingSuspend { db.findByName(name) }.getOrElse { return Superseded.UNKNOWN }
        val ok = runCatchingSuspend {
            dao.upsertSuperseded(
                com.baba.callvault.data.recordings.db.RepairSupersededEntry(
                    originalName = name, originalLocalUri = row?.localUri, originalLocalSize = row?.localSizeBytes,
                    originalDriveUri = row?.driveUri, originalDriveSize = row?.driveSizeBytes, repairedName = repaired, repairId = "",
                    confirmed = false, at = System.currentTimeMillis(),
                ),
            )
        }.isSuccess
        if (ok) DriveCopyJournal.record(context, SafeLine.of(LibraryLines.USERDATA_ORIGINAL_HIDDEN_AGAIN))
        return if (ok) Superseded.YES else Superseded.UNKNOWN
    }

    /** Rebuilds the merge manifest of [mergedName] from its sidecar's `merged_from` (a new phone: recordings.db did not travel). */
    suspend fun rebuildManifest(context: Context, mergedName: String, block: UserBlock): Boolean {
        if (block.mergedFrom.isEmpty()) return false
        val dao = RecordingDatabase.get(context).mergePartDao()
        if (dao.partsOf(mergedName).isNotEmpty()) return false
        dao.insertAll(
            block.mergedFrom.mapIndexed { i, p ->
                MergePartEntry(
                    mergedName = mergedName, position = i + 1, partName = p.name, frameStart = p.frameStart, frameCount = p.frameCount,
                    startTimeUs = p.offsetMs * 1000, durationUs = p.durationMs * 1000, originalLastModified = p.originalLastModified,
                    encoderDelayUs = p.encoderDelayUs, encoderPaddingUs = p.encoderPaddingUs,
                )
            }
        )
        return true
    }
}
