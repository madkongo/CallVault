/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashFileLines

/**
 * PART A: app start and the worker. Nothing half-done is stranded:
 * - a MOVING entry is finished as a trash (F1, F2, A10); its copy is looked for in both folders (review H2b, M2);
 * - RESTORING is finished as a restore (a restore whose move did not answer stays RESTORING until the copy is found, review H2a);
 * - EMPTYING is finished as an empty (automatic: the freeze holds it), all in one batch;
 * - text entries left RESTORING or EMPTYING go through [TextTrash] (no file is involved); a MOVING text entry is complete (part D
 *   writes entry and payload in one transaction) and is settled to IN_TRASH;
 * - an IN_TRASH entry whose Drive copy the catalog holds again (the rollback walk) is restored: the library wins;
 * - a file in a `.CallVault trash` folder that no entry tracks (review H2b) is adopted as an entry that hides nothing, with the
 *   default keep time, so it is emptied in time and never left there for good.
 * UNRECOGNISED is left alone.
 */
internal class TrashDrain(
    private val context: Context,
    private val store: TrashStore,
    private val put: TrashPut,
    private val restorer: TrashRestore,
    private val emptier: TrashEmpty,
    private val trash: RecordingTrashImpl,
    private val clock: () -> Long,
) {
    private val log = TrashLog(context)

    suspend fun drain(): Int {
        val all = runCatchingSuspend { store.all() }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return 0 }
        val listings = TrashListings(context)
        var finished = 0
        var rollback = 0
        val halfDone = all.count { it.state == TrashState.MOVING || it.state == TrashState.RESTORING || it.state == TrashState.EMPTYING }
        for (e in all) {
            val key = e.key()
            when (e.state) {
                TrashState.MOVING -> if (finishMoving(e, listings)) finished++
                TrashState.RESTORING -> if (finishRestoring(e, listings)) finished++
                TrashState.IN_TRASH -> if (!e.kind.isText && backInLibrary(e) && trash.restoreOne(key) is RestoreResult.Restored) rollback++
                TrashState.EMPTYING, TrashState.UNRECOGNISED -> Unit
            }
        }
        val emptying = all.filter { it.state == TrashState.EMPTYING }.map { it.key() }
        if (emptying.isNotEmpty()) finished += trash.rollBack(emptier.emptyKeys(emptying, automatic = true, trigger = TrashOp.DRAIN)).emptied.size
        val adopted = adoptOrphans(all, listings)
        if (halfDone > 0 || rollback > 0) log.line(SafeLine.of(TrashFileLines.DRAIN, Arg.count(finished), Arg.count(halfDone), Arg.count(rollback)))
        if (adopted > 0) log.line(SafeLine.of(TrashFileLines.ORPHANS_ADOPTED, Arg.count(adopted)))
        return finished + rollback
    }

    private suspend fun finishMoving(e: TrashEntry, listings: TrashListings): Boolean {
        val key = e.key()
        if (e.kind.isText) {
            return RecordingDeleter.withDeleteLock {
                fresh(key, TrashState.MOVING)?.let { runCatchingSuspend { store.setState(key, TrashState.IN_TRASH, clock()) }.getOrDefault(false) }
            } == true
        }
        return RecordingDeleter.withDeleteLock { fresh(key, TrashState.MOVING)?.let { put.finish(it, listings) } } is TrashPut.One.Done
    }

    private suspend fun finishRestoring(e: TrashEntry, listings: TrashListings): Boolean {
        val key = e.key()
        return RecordingDeleter.withDeleteLock {
            fresh(key, TrashState.RESTORING)?.let { if (e.kind.isText) TextTrash.restore(context, key) else restorer.restore(it, listings) }
        } is RestoreResult.Restored
    }

    /** The entry as it is now, under the lock, when it is still in [state] (another step may have finished it meanwhile). */
    private suspend fun fresh(key: TrashKey, state: TrashState): TrashEntry? =
        runCatchingSuspend { store.find(key) }.getOrNull()?.takeIf { it.state == state }

    /** The rollback walk: the catalog lists this entry's Drive copy again. A failed read is "no" (nothing is acted on). */
    private suspend fun backInLibrary(e: TrashEntry): Boolean {
        val drive = e.driveUri ?: return false
        if (!e.hidesName) return false
        val row = runCatchingSuspend { RecordingDatabase.get(context).recordingDao().findByName(e.displayName) }.getOrNull() ?: return false
        return row.driveUri?.let { RecordingDeleter.keyOf(Uri.parse(it)) == RecordingDeleter.keyOf(Uri.parse(drive)) } == true
    }

    /**
     * Review H2b: every file in a trash folder (the recording folder's, and each entry's own parent's) that no entry tracks becomes an
     * IN_TRASH entry that hides nothing, with the default keep time. A sidecar goes with its audio when that is adopted too. A folder
     * that does not list is skipped (unknown): nothing is adopted on a guess. Returns how many entries were made.
     */
    private suspend fun adoptOrphans(known: List<TrashEntry>, listings: TrashListings): Int {
        val now = runCatchingSuspend { store.all() }.getOrNull() ?: known
        val tracked = now.flatMap { listOfNotNull(it.trashLocalUri, it.origLocalUri) + it.sidecarList() }.map { keyOf(it) }.toSet()
        val parents = (now.mapNotNull { it.localParentUri?.let(Uri::parse) } +
            listOfNotNull(AppPreferences(context).getRecordingFolderUri()?.let(TrashDocs::treeRoot))).distinct()
        var made = 0
        val leftovers = Leftovers()
        for (parent in parents) {
            val folder = listings.trashFolderOf(parent) ?: continue
            val files = listings.fresh(folder)?.byName ?: continue
            // A name a half-done entry still owns is that entry's to settle (the drain above left it unknown): never a second entry.
            val owned = now.filter { it.state == TrashState.MOVING || it.state == TrashState.RESTORING }.map { it.displayName }.toSet()
            val untracked = files.filterKeys { it != TrashFolder.NOMEDIA && it !in owned }.filterValues { keyOf(it.toString()) !in tracked }
            val sidecarOf = untracked.keys.flatMap { audio -> TrashListings.sidecarNames(audio).map { it to audio } }.toMap()
            for ((name, uri) in untracked) {
                // Review M3: a sidecar a restore could not move back belongs to a call in the library: moved back, never adopted.
                if (RecordingCatalog.isSidecarFile(name) && leftovers.handled(name, uri, folder, parent, listings)) continue
                if (sidecarOf[name]?.let { it in untracked } == true) continue // goes with its audio's entry
                val sidecars = TrashListings.sidecarNames(name).mapNotNull { untracked[it] }
                if (RecordingDeleter.withDeleteLock { adopt(name, uri, sidecars, parent) }) made++
            }
        }
        leftovers.log()
        return made
    }

    /**
     * Review M3: the leftover sidecars of restored calls. A sidecar whose base name is a library call's is moved back to [parent]
     * (under the delete lock); one that will not move stays where it is, tried again at the next drain. The library is read once
     * per drain, and only when such a file is found; a library that cannot be read adopts nothing that looks like a sidecar.
     */
    private inner class Leftovers {
        private var bases: Set<String>? = null
        private var read = false
        private var moved = 0
        private var left = 0
        private var unread = 0

        /** True when [name] is a leftover (moved back, or left for the next drain), false when it may be adopted as before. */
        suspend fun handled(name: String, uri: Uri, folder: Uri, parent: Uri, listings: TrashListings): Boolean {
            if (!read) {
                read = true
                bases = runCatchingSuspend { RecordingDatabase.get(context).recordingDao().getAll().map { it.displayName.substringBeforeLast('.') }.toSet() }
                    .onFailure { log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it))) }
                    .getOrNull()
            }
            val known = bases ?: return true.also { unread++ }
            if (name.substringBeforeLast('.') !in known) return false
            val r = RecordingDeleter.withDeleteLock { TrashFolder.moveOut(context, uri, folder, parent, listings) }
            if (r is TrashFolder.MoveResult.Moved) moved++ else left++
            return true
        }

        fun log() {
            if (moved + left > 0) log.line(SafeLine.of(TrashFileLines.SIDECARS_MOVED_BACK, Arg.count(moved), Arg.count(left)))
            if (unread > 0) log.line(SafeLine.of(TrashFileLines.SIDECARS_LIBRARY_UNREAD, Arg.count(unread)))
        }
    }

    private suspend fun adopt(name: String, uri: Uri, sidecars: List<Uri>, parent: Uri): Boolean {
        val meta = TrashDocs.meta(context, uri) as? TrashDocs.Meta.Present ?: return false
        if (meta.isDir) return false
        // Under the lock, read again: a trash that ran since the listing may track this file now.
        val all = runCatchingSuspend { store.all() }.getOrNull() ?: return false
        if (all.any { e -> (listOfNotNull(e.trashLocalUri, e.origLocalUri) + e.sidecarList()).any { keyOf(it) == keyOf(uri.toString()) } }) return false
        val at = clock()
        val taken = all.filter { it.displayName == name }
        val slot = (at until at + FREE_SLOT_TRIES).firstOrNull { t -> taken.none { it.kind == TrashKind.RECORDING && it.trashedAt == t } } ?: return false
        val sidecarSizes = sidecars.sumOf { ((TrashDocs.meta(context, it) as? TrashDocs.Meta.Present)?.size ?: 0L).coerceAtLeast(0L) }
        val entry = TrashEntry(
            displayName = name, kind = TrashKind.RECORDING, state = TrashState.IN_TRASH, hidesName = false, trashedAt = slot,
            keepDays = TrashSettings.DEFAULT_KEEP_DAYS, localPlacement = LocalPlacement.MOVED, origLocalUri = null,
            localParentUri = parent.toString(), trashLocalUri = uri.toString(), localSize = meta.size, localModified = meta.modified,
            driveUri = null, driveSize = null, driveModified = null, sidecarUris = TrashEntry.joinSidecars(sidecars.map { it.toString() }),
            catalogJson = null, label = null, appKey = null, durationMs = null,
            bytes = meta.size.coerceAtLeast(0L) + sidecarSizes, lastTryAt = 0L,
        )
        return runCatchingSuspend { store.put(entry) }.onFailure { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))) }.isSuccess
    }

    private fun keyOf(raw: String): String = runCatching { RecordingDeleter.keyOf(Uri.parse(raw)) }.getOrDefault(raw)

    private companion object {
        const val FREE_SLOT_TRIES = 1_000L
    }
}
