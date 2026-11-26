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
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend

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
    ): Report {
        enqueue(context, names)
        return drain(context, io, maxReads).also {
            // What one pass could not read is carried on by the backfill worker now, not at the next process start.
            if (it.deferred > 0) UserSidecarBackfill.scheduleNow(context)
        }
    }

    /** True when names still wait to be checked. */
    suspend fun hasPending(context: Context): Boolean =
        TranscriptDatabase.exists(context) && TranscriptDatabase.get(context).userSyncDao().reconcilePendingCount() > 0

    /** One pass over the queue, at most [maxReads] sidecar reads. A name is cleared only once checked in every folder. */
    suspend fun drain(context: Context, io: SidecarFolderIo = UserSidecar.ioFactory(context), maxReads: Int = MAX_READS): Report {
        if (!TranscriptDatabase.exists(context)) return Report(0, 0, 0, 0)
        val tdb = TranscriptDatabase.get(context)
        val pending = tdb.userSyncDao().reconcilePending(QUEUE_PEEK)
        if (pending.isEmpty()) return Report(0, 0, 0, 0)
        val prefs = AppPreferences(context)
        val folders = listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri())
        // One listing per folder for the whole pass. A folder that cannot be listed is skipped (a Drive that is offline must not
        // hold the queue); the keep rule still protects a call by what its sidecar says.
        val listings = folders.mapNotNull { f -> io.list(f)?.let { f to index(it) } }
        // Not one folder could be read: nothing was checked, so nothing is cleared (the queue waits, and the keep rule protects).
        if (folders.isNotEmpty() && listings.isEmpty()) return Report(0, 0, 0, pending.size)
        var adopted = 0
        var rewritten = 0
        var ignored = 0
        var reads = 0
        val checked = ArrayList<String>()
        val lacking = ArrayList<String>()
        for (name in pending) {
            if (reads >= maxReads) break
            val jsonName = MetadataSidecar.sidecarNameFor(name)
            var any = false
            // Checked only when EVERY configured folder was listed and every sidecar in them was read: a Drive that was offline, a
            // read cap that fell between its two folders, or a read that failed leaves the name queued (round 3, N1/N4).
            var everyFolderRead = listings.size == folders.size
            for ((_, files) in listings) {
                val uri = files.json[jsonName] ?: continue
                if (reads >= maxReads) { everyFolderRead = false; break }
                reads++
                any = true
                val text = io.read(uri)
                if (text == null) everyFolderRead = false
                val read = UserBlockFormat.read(text)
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
            if (everyFolderRead) {
                checked += name
                if (!any) lacking += name
            }
        }
        // Orphans: a sidecar whose audio is not in a folder, for names that had no sidecar of their own. Best effort; the orphan
        // itself stays in its folder (and protects its file by content key) whether or not it is matched now.
        val orphanBudget = (maxReads - reads).coerceAtLeast(0)
        if (lacking.isNotEmpty() && orphanBudget > 0) {
            val working = lacking.toMutableList()
            for ((folder, files) in listings) adoptFromOrphans(context, io, folder, files, working, orphanBudget)
        }
        if (checked.isNotEmpty()) checked.chunked(500).forEach { tdb.userSyncDao().clearReconcile(it) }
        if (adopted > 0 || rewritten > 0) {
            // Counts only: no name, tag or number.
            DriveCopyJournal.record(context, "user data: adopted $adopted from sidecars, $rewritten sidecar(s) to rewrite, $ignored for other bytes")
            if (rewritten > 0) UserDataStore.requestWrite(context)
        }
        return Report(adopted, rewritten, ignored, pending.size - checked.size)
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
