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
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend

/**
 * Applies [ReconcileRules] to recordings the app has just met under a name: the first-run seed, a rescan that catalogues
 * a new file, a re-link after a rename, an attach and the backfill (BabApps #431). Never from the UI thread; at most
 * [MAX_READS] sidecar reads per run, and the rest waits for the next pass.
 *
 * Also matches an **orphan sidecar** (no audio of its name) to a new file by size, then content key (rule 5), so a file
 * renamed or moved outside the app keeps its star and tags even when the catalog never saw the old name.
 */
object UserDataReconciler {

    private const val TAG = "CV:UserReconcile"
    const val MAX_READS = 200

    data class Report(val adopted: Int, val rewritten: Int, val ignored: Int, val deferred: Int)

    suspend fun reconcile(
        context: Context,
        names: Collection<String>,
        io: SidecarFolderIo = UserSidecar.ioFactory(context),
        maxReads: Int = MAX_READS,
    ): Report {
        if (names.isEmpty()) return Report(0, 0, 0, 0)
        val prefs = AppPreferences(context)
        val folders = listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri())
        var adopted = 0
        var rewritten = 0
        var ignored = 0
        var reads = 0
        val pending = names.toMutableList()
        val tdb = TranscriptDatabase.get(context)
        for (folder in folders) {
            val listing = io.list(folder) ?: continue
            val audioBases = listing.names.filter { RecordingsRepository.isAudioName(it) }.mapTo(HashSet()) { it.substringBeforeLast('.', it) }
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val name = iterator.next()
                val at = listing.names.indexOf(MetadataSidecar.sidecarNameFor(name))
                if (at < 0) continue
                if (reads >= maxReads) break
                reads++
                val read = UserBlockFormat.read(io.read(listing.uris[at]))
                val entry = RecordingDatabase.get(context).recordingDao().findByName(name)
                val fileKey = entry?.fingerprint?.let { FileFingerprint.parse(it)?.contentKey() }
                val db = ReconcileRules.Db(
                    starred = tdb.favouriteDao().isFavourite(name),
                    tags = tdb.tagDao().tagsFor(name).toSet(),
                    ledger = tdb.userSyncDao().find(name),
                )
                val decision = ReconcileRules.decide(read, db, fileKey)
                if (apply(context, tdb, name, read, decision)) {
                    if (decision.adoptStar || decision.adoptTags.isNotEmpty()) adopted++
                    if (decision.rewriteSidecar) rewritten++
                }
                if (decision.ignored) ignored++
                // A merge output seeded onto a new phone gets its un-merge manifest back from its own sidecar.
                if (read is UserRead.Present && !decision.ignored) rebuildManifest(context, name, read.block)
                iterator.remove()
            }
            // Orphans: a sidecar whose audio is not in this folder, for names that had no sidecar of their own.
            if (reads < maxReads) reads += adoptFromOrphans(context, io, folder, listing, audioBases, pending, maxReads - reads)
        }
        val deferred = pending.size
        if (adopted > 0 || rewritten > 0) {
            // Counts only: no name, tag or number.
            DriveCopyJournal.record(context, "user data: adopted $adopted from sidecars, $rewritten sidecar(s) to rewrite, $ignored for other bytes")
            if (rewritten > 0) UserDataStore.requestWrite(context)
        }
        return Report(adopted, rewritten, ignored, deferred)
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

    /** Rule 5. Returns how many sidecar reads it used. */
    private suspend fun adoptFromOrphans(
        context: Context, io: SidecarFolderIo, folder: Uri, listing: com.baba.callvault.system.storage.DriveCopyProtocol.Listing,
        audioBases: Set<String>, pending: MutableList<String>, budget: Int,
    ): Int {
        val orphanIndexes = listing.names.indices.filter { i ->
            val n = listing.names[i]
            n.endsWith(".json") && !n.endsWith(".md") && n.removeSuffix(".json").let { it !in audioBases } && n.removeSuffix(".json").let { b -> pending.none { it.substringBeforeLast('.', it) == b } }
        }
        if (orphanIndexes.isEmpty() || pending.isEmpty()) return 0
        var reads = 0
        val tdb = TranscriptDatabase.get(context)
        val dao = RecordingDatabase.get(context).recordingDao()
        val orphans = mutableListOf<Triple<Int, UserBlock, Long?>>()
        for (i in orphanIndexes) {
            if (reads >= budget) break
            reads++
            val read = UserBlockFormat.read(io.read(listing.uris[i]))
            val block = (read as? UserRead.Present)?.block ?: continue
            if (block.isEmpty || block.contentKey == null) continue
            orphans += Triple(i, block, block.contentKey.split(':').getOrNull(1)?.toLongOrNull())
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
            val (index, block, _) = match
            runCatchingSuspend {
                tdb.withTransaction {
                    if (block.starred) tdb.favouriteDao().add(name)
                    block.tags.forEach { tdb.tagDao().add(RecordingTagEntry(name, it)) }
                    tdb.userSyncDao().adopt(name, key, block.rev, System.currentTimeMillis())
                }
                // The file now has its own sidecar name: follow it, so there is one sidecar per recording again.
                if (!io.rename(listing.uris[index], MetadataSidecar.sidecarNameFor(name))) {
                    UserDataStore.bump(tdb, listOf(name))
                    UserDataStore.requestWrite(context)
                }
            }.onFailure { AppLogger.w(TAG, "Could not adopt an orphan sidecar: ${it.javaClass.simpleName}") }
            orphans.remove(match)
            iterator.remove()
        }
        return reads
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
