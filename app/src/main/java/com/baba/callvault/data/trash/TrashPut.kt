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
import com.baba.callvault.data.merge.matchesSelection
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingDeleter.CopyKind
import com.baba.callvault.data.recordings.RecordingDeleter.CopyPlace
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashFileLines

/**
 * The trash step (#539 part A, design §1.2, §1.5; F1, F2, F4, F5). Runs INSIDE [RecordingDeleter.withDeleteLock]; the caller holds it.
 *
 * Order, so a process death at any point is finished as a trash, never as a delete (A10):
 * 1. every copy is read first (identity: size and last-modified); an UNKNOWN copy stops this name before anything is written;
 * 2. the entry is journalled MOVING (journal first, act second);
 * 3. the phone copy and its sidecars move into the trash folder, or are marked where they are (never copied);
 * 4. the catalog row is dropped with no cascade (or, for U9, only the trashed copies are crossed off);
 * 5. the entry becomes IN_TRASH.
 * [finish] is steps 3-5 and is also the drain's resume of a MOVING entry.
 */
internal class TrashPut(
    private val context: Context,
    private val store: TrashStore,
    private val keepDays: () -> Int,
    private val clock: () -> Long,
) {
    private val log = TrashLog(context)

    /** What one name's trash did. */
    sealed interface One {
        data class Done(val moved: Boolean, val marked: Boolean) : One
        data class Kept(val survivors: List<CopyPlace>) : One
        data object Failed : One

        /** A merge or un-merge holds this call: it was not touched, and the rest of the batch went on. */
        data object Held : One
    }

    /**
     * Trashes [items], one name at a time, each under its OWN hold of the delete lock (review M1: a long batch never holds up the
     * deleter). [wanted] is asked under each hold; when it says no, the names not yet started are left alone. Null when it said no
     * before the first name: nothing was touched. The folders are listed once for the whole batch ([TrashListings]).
     */
    suspend fun trashItems(items: List<RecordingItem>, wanted: () -> Boolean): PutResult? {
        val listings = TrashListings(context)
        val results = ArrayList<Pair<String, One>>()
        for ((name, its) in items.groupBy { it.displayName }) {
            results += RecordingDeleter.withDeleteLock {
                if (!wanted()) return@withDeleteLock null
                // A call a merge or un-merge holds is not trashed now; only it is skipped, and the outcome names it.
                if (com.baba.callvault.data.merge.MergeGuard.refuse(context, name, com.baba.callvault.data.merge.MergeGuard.Act.TRASH)) return@withDeleteLock name to One.Held
                trashName(name, its, listings)
            } ?: break
        }
        return if (results.isEmpty()) null else collect(results)
    }

    /** [trashItems] for chosen copies of one name; null when [wanted] said no. */
    suspend fun trashUris(name: String, uris: List<Uri>, hidesName: Boolean, wanted: () -> Boolean): PutResult? = RecordingDeleter.withDeleteLock {
        if (!wanted()) return@withDeleteLock null
        if (com.baba.callvault.data.merge.MergeGuard.refuse(context, name, com.baba.callvault.data.merge.MergeGuard.Act.TRASH)) return@withDeleteLock collect(listOf(name to One.Held))
        val row = runCatchingSuspend { catalog().findByName(name) }.getOrElse { return@withDeleteLock failed(it) }
        val local = uris.firstOrNull { !isDrive(it) }
        val drive = uris.firstOrNull { isDrive(it) }
        collect(listOf(name to trashOne(name, row, local, drive, hidesName, label = null, appKey = null, listings = TrashListings(context))))
    }

    private suspend fun trashName(name: String, items: List<RecordingItem>, listings: TrashListings): Pair<String, One> {
        val row = runCatchingSuspend { catalog().findByName(name) }.getOrElse { log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it))); return name to One.Failed }
        if (items.any { !it.matchesSelection(row) }) {
            log.line(SafeLine.of(TrashFileLines.SELECTION_CHANGED))
            return name to One.Failed
        }
        // The row's copies, and the screen's own URI when the row does not hold it (a screen's URI belongs to its own name).
        val shown = items.map { it.uri }
        val local = row?.localUri?.let(Uri::parse) ?: shown.firstOrNull { !isDrive(it) }
        val drive = row?.driveUri?.let(Uri::parse) ?: shown.firstOrNull { isDrive(it) }
        val item = items.first()
        return name to trashOne(name, row, local, drive, hidesName = true, label = item.contactName, appKey = item.voipApp, listings = listings)
    }

    private suspend fun trashOne(
        name: String, row: RecordingEntry?, local: Uri?, drive: Uri?, hidesName: Boolean, label: String?, appKey: String?, listings: TrashListings,
    ): One {
        // A retry of a trash whose move did not answer (review M2) finishes THAT entry: never a second entry for the same file.
        val pending = runCatchingSuspend { store.entriesFor(name) }
            .getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return One.Failed }
            .firstOrNull { it.kind == TrashKind.RECORDING && it.state == TrashState.MOVING }
        if (pending != null) return finish(pending, listings)
        // 1. Read every copy first. An unknown copy (an SD card removed, Drive offline) stops the name: nothing written, nothing touched.
        val localMeta = local?.let { TrashDocs.meta(context, it) }
        val driveMeta = drive?.let { TrashDocs.meta(context, it) }
        val unknown = listOfNotNull(
            local?.takeIf { localMeta == TrashDocs.Meta.Unknown }?.let { CopyPlace(CopyKind.DEVICE, it, unknown = true) },
            drive?.takeIf { driveMeta == TrashDocs.Meta.Unknown }?.let { CopyPlace(CopyKind.DRIVE, it, unknown = true) },
        )
        if (unknown.isNotEmpty()) return One.Kept(unknown).also { log.line(SafeLine.of(TrashFileLines.TRASH_KEPT, Arg.count(unknown.size))) }
        val lm = localMeta as? TrashDocs.Meta.Present
        val dm = driveMeta as? TrashDocs.Meta.Present
        val parent = local?.takeIf { lm != null }?.let { TrashDocs.treeRoot(it) }
        val sidecars = if (lm != null && parent != null) sidecarsIn(parent, name, listings) else emptyList()
        // 2. Journal first.
        val entry = TrashEntry(
            displayName = name, kind = TrashKind.RECORDING, state = TrashState.MOVING, hidesName = hidesName, trashedAt = freeTrashedAt(name) ?: return One.Failed,
            keepDays = keepDays(), localPlacement = if (lm != null) LocalPlacement.MARKED else LocalPlacement.NONE,
            origLocalUri = local?.takeIf { lm != null }?.toString(), localParentUri = parent?.toString(), trashLocalUri = null,
            localSize = lm?.size, localModified = lm?.modified, driveUri = drive?.takeIf { dm != null }?.toString(), driveSize = dm?.size,
            driveModified = dm?.modified, sidecarUris = TrashEntry.joinSidecars(sidecars.map { it.second.toString() }),
            catalogJson = row?.let(TrashCatalogRow::encode), label = label, appKey = appKey, durationMs = row?.durationSeconds?.let { it * 1000 },
            bytes = (lm?.size ?: 0L).coerceAtLeast(0L) + sidecars.sumOf { it.first.coerceAtLeast(0L) }, lastTryAt = 0L,
        )
        runCatchingSuspend { store.put(entry) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return One.Failed }
        // 3-5.
        return finish(entry, listings)
    }

    /**
     * The trashedAt for a new entry of [name]: now, or the next free millisecond when an older entry of the same name holds it (an
     * older entry is never replaced, part D's key rule). Null when the store cannot be read or no slot is free: nothing is trashed.
     */
    private suspend fun freeTrashedAt(name: String): Long? {
        val now = clock()
        val taken = runCatchingSuspend { store.entriesFor(name) }
            .getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return null }
            .filter { it.kind == TrashKind.RECORDING }.mapTo(HashSet()) { it.trashedAt }
        return (now until now + FREE_SLOT_TRIES).firstOrNull { it !in taken }
    }

    /** Steps 3-5 for a MOVING entry: the first run, or the drain's resume after a process death (F1, F2). */
    suspend fun finish(start: TrashEntry, listings: TrashListings): One {
        val placed = place(start, listings) ?: return One.Kept(listOfNotNull(start.origLocalUri?.let { CopyPlace(CopyKind.DEVICE, Uri.parse(it), unknown = true) }))
        if (placed != start) runCatchingSuspend { store.put(placed) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return One.Failed }
        if (!dropFromCatalog(placed)) return One.Failed
        val done = placed.copy(state = TrashState.IN_TRASH)
        runCatchingSuspend { store.put(done) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return One.Failed }
        return One.Done(moved = done.localPlacement == LocalPlacement.MOVED, marked = done.localPlacement == LocalPlacement.MARKED)
    }

    /** Where the phone copy is now: moved, marked in place, or none. Null = the provider could not say: the entry stays MOVING. */
    private suspend fun place(e: TrashEntry, listings: TrashListings): TrashEntry? {
        val orig = e.origLocalUri?.let(Uri::parse)
        if (e.localPlacement != LocalPlacement.MARKED || orig == null) return e
        val parent = e.localParentUri?.let(Uri::parse) ?: TrashDocs.treeRoot(orig) ?: return e
        val folder = TrashFolder.ensure(context, parent, listings) ?: return e // F5: mark in place
        return when (val r = TrashFolder.moveIn(context, orig, parent, folder, listings)) {
            is TrashFolder.MoveResult.Moved -> moved(e, r.newUri, folder, parent, listings)
            TrashFolder.MoveResult.MarkInPlace -> e // F4
            TrashFolder.MoveResult.Unknown -> alreadyMoved(e, folder, parent, listings)
        }
    }

    /**
     * F2 and review H2b: the move may have happened before a process death or a timeout. The name is looked for in BOTH the trash
     * folder and the parent (fresh listings). In the trash folder with the entry's size: ours, adopted (never an untracked orphan).
     * Still in the parent: the move did not happen, the copy is marked in place. Gone from both: no phone copy. Anything else: null,
     * the entry stays MOVING for the drain.
     */
    private suspend fun alreadyMoved(e: TrashEntry, folder: Uri, parent: Uri, listings: TrashListings): TrashEntry? =
        when (val w = listings.locate(e)) {
            is TrashListings.Where.InTrash -> moved(e, w.uri, folder, parent, listings)
            is TrashListings.Where.InParent -> e.copy(origLocalUri = w.uri.toString())
            TrashListings.Where.Gone -> e.copy(localPlacement = LocalPlacement.NONE, origLocalUri = null)
            TrashListings.Where.Unknown -> null.also { log.line(SafeLine.of(TrashFileLines.TRASH_KEPT, Arg.count(1))) }
        }

    /** The audio is in the trash folder: its identity is read again there, and the sidecars follow it (each one may stay). */
    private suspend fun moved(e: TrashEntry, newUri: Uri, folder: Uri, parent: Uri, listings: TrashListings): TrashEntry {
        val meta = TrashDocs.meta(context, newUri) as? TrashDocs.Meta.Present
        val now = ArrayList<String>()
        var stayed = 0
        var unanswered = 0
        for (raw in e.sidecarList()) {
            when (val r = TrashFolder.moveIn(context, Uri.parse(raw), parent, folder, listings)) {
                is TrashFolder.MoveResult.Moved -> { now += r.newUri.toString() }
                TrashFolder.MoveResult.MarkInPlace -> { now += raw; stayed++ }
                TrashFolder.MoveResult.Unknown -> unanswered++
            }
        }
        // A sidecar that did not answer may already be in the trash folder (F2): adopted by its own name, which follows the audio's.
        if (unanswered > 0) {
            val inTrash = listings.fresh(folder)?.byName.orEmpty()
            TrashListings.sidecarNames(e.displayName).mapNotNull { inTrash[it]?.toString() }.filter { it !in now }.forEach { now += it }
        }
        if (stayed > 0) log.line(SafeLine.of(TrashFileLines.SIDECARS_NOT_MOVED, Arg.count(stayed)))
        return e.copy(
            localPlacement = LocalPlacement.MOVED, trashLocalUri = newUri.toString(), localSize = meta?.size ?: e.localSize,
            localModified = meta?.modified ?: e.localModified, sidecarUris = TrashEntry.joinSidecars(now),
        )
    }

    /**
     * Step 4: the row goes with NO cascade (the data stays, hidden by the entry). A partial trash (U9, [TrashEntry.hidesName] false)
     * crosses off only the trashed copies. Read back: a row still there is a failure, the entry stays MOVING for the drain.
     */
    private suspend fun dropFromCatalog(e: TrashEntry): Boolean {
        val ok = runCatchingSuspend {
            if (e.hidesName) {
                RecordingCatalog.forgetName(context, e.displayName)
                catalog().findByName(e.displayName) == null
            } else {
                listOfNotNull(e.origLocalUri, e.driveUri).forEach { RecordingCatalog.removeCopyByUri(context, Uri.parse(it), reason = null) }
                listOfNotNull(e.origLocalUri, e.driveUri).none { catalog().findByUri(it) != null }
            }
        }.getOrElse { log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it))); false }
        return ok
    }

    /** The phone sidecars of [name] in its folder, with their sizes. A folder that cannot be listed gives none (they stay, logged). */
    private fun sidecarsIn(folder: Uri, name: String, listings: TrashListings): List<Pair<Long, Uri>> {
        val listed = listings.children(folder) ?: return emptyList<Pair<Long, Uri>>().also { log.line(SafeLine.of(TrashFileLines.SIDECARS_NOT_MOVED, Arg.count(2))) }
        return TrashListings.sidecarNames(name).mapNotNull { n ->
            listed.byName[n]?.let { uri -> ((TrashDocs.meta(context, uri) as? TrashDocs.Meta.Present)?.size ?: 0L) to uri }
        }
    }

    /** What a trash call did, and whether it moved any phone copy (the low-space check then runs, F13). */
    data class PutResult(val outcome: TrashOutcome, val movedAny: Boolean)

    private fun collect(results: List<Pair<String, One>>): PutResult {
        val done = results.filter { it.second is One.Done }
        val outcome = TrashOutcome(
            trashed = done.map { it.first },
            markedInPlace = done.filter { (it.second as One.Done).marked }.map { it.first },
            survivors = results.flatMap { (it.second as? One.Kept)?.survivors.orEmpty() },
            failed = results.any { it.second == One.Failed },
            held = results.filter { it.second == One.Held }.map { it.first },
        )
        log.line(SafeLine.of(TrashFileLines.TRASHED, Arg.count(outcome.trashed.size), Arg.count(outcome.markedInPlace.size), Arg.count(outcome.survivors.size), Arg.count(results.count { it.second == One.Failed }), Arg.line(com.baba.callvault.data.recordings.RemovedStamps.of(outcome.trashed))))
        if (outcome.held.isNotEmpty()) log.line(SafeLine.of(TrashFileLines.TRASH_HELD, Arg.count(outcome.held.size)))
        return PutResult(outcome, done.any { (it.second as One.Done).moved })
    }


    private fun failed(e: Throwable): PutResult {
        log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(e)))
        return PutResult(TrashOutcome(emptyList(), emptyList(), emptyList(), failed = true), movedAny = false)
    }

    private fun isDrive(uri: Uri) = RecordingsRepository.copyLabelOf(context, uri) == com.baba.callvault.data.recordings.DeleteLog.DRIVE

    private fun catalog() = RecordingDatabase.get(context).recordingDao()

    private companion object {
        /** How many milliseconds after now a new entry tries (as part D's text writer): that many same-name trashes in one go is not real. */
        const val FREE_SLOT_TRIES = 1_000L
    }
}
