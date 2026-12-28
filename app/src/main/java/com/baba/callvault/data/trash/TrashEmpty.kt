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
import com.baba.callvault.data.recordings.DeletedBy
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RemovedStamps
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashFileLines

/**
 * Empty, for good (#539 part A, design §1.5 "Empty" steps 1-4; F6, F8, F9, F12, F14, F16). Reuses today's delete, never a new one.
 *
 * 1. Under the delete lock: every copy is read and checked against the entry's identity. Unknown keeps everything (F8). A Drive copy
 *    that changed outside the app is NOT deleted: it goes back to the library (F6). One the library holds again (a rollback) stops the
 *    empty: the drain restores that entry. The entry is journalled EMPTYING.
 * 2. With the lock RELEASED (it is not re-entrant): [RecordingDeleter.deleteCopies] on exactly those documents, recording nothing
 *    (the entry is the journal). A trashed name has no catalog row, so the deleter's own cascade never runs here.
 * 3. Under the lock again: only when every copy is proven gone, [TranscriptCascade.deleteFor] USER_DELETE runs, once, and the entry is
 *    dropped. A survivor puts the entry back IN_TRASH with its data. The library folders' leftover sidecars of the emptied names go
 *    once per batch, after the loop, from one bounded listing per folder (review M1).
 *
 * A phone copy missing where the entry says is looked for in BOTH the trash folder and its parent; it is gone only when both list in
 * full without it (review H2). Found back in the library folder: the entry is a restore that landed, journalled RESTORING for the drain.
 */
internal class TrashEmpty(private val context: Context, private val store: TrashStore, private val clock: () -> Long) {

    private val log = TrashLog(context)

    private sealed interface Plan {
        data class Keep(val reason: KeptReason) : Plan
        /** [fileLeft]: F9, the user's own tap on a copy in a folder the app no longer reaches; the file stays there (review M8). */
        data class Act(val entry: TrashEntry, val uris: List<Uri>, val giveBack: Boolean, val fileLeft: Boolean = false) : Plan
    }

    /** The phone copy, read under the bound. [Here] carries where it is now ([entry] points there). */
    internal sealed interface Copy {
        data class Here(val uri: Uri, val meta: TrashDocs.Meta.Present, val entry: TrashEntry) : Copy
        data object Gone : Copy
        data object Unknown : Copy
        /** A trashed (moved) copy found back in its library folder: a restore that landed. */
        data object BackInLibrary : Copy
    }

    /** Empties [keys] one at a time, each under its own holds of the lock. [automatic]: the timer or the drain; false: the user's tap. */
    suspend fun emptyKeys(keys: List<TrashKey>, automatic: Boolean, trigger: TrashOp): EmptyOutcome {
        val listings = TrashListings(context)
        val emptied = ArrayList<TrashKey>()
        val cascaded = ArrayList<String>()
        val kept = LinkedHashMap<TrashKey, KeptReason>()
        for (k in keys) {
            val r = emptyOne(k, automatic, listings, cascaded)
            if (r == null) emptied += k else kept[k] = r
        }
        cleanLibrarySidecars(cascaded, automatic, listings)
        if (keys.isNotEmpty()) log.line(SafeLine.of(TrashFileLines.EMPTIED, Arg.code(trigger), Arg.count(emptied.size), Arg.count(kept.size), Arg.line(RemovedStamps.of(emptied.map { it.displayName }))))
        kept.values.toSet().forEach { log.line(SafeLine.of(TrashFileLines.EMPTY_KEPT, Arg.code(it))) }
        return EmptyOutcome(emptied, kept)
    }

    /** One entry; null when it is gone for good, else why it was kept. A name whose data went is added to [cascaded]. */
    private suspend fun emptyOne(key: TrashKey, automatic: Boolean, listings: TrashListings, cascaded: MutableList<String>): KeptReason? {
        if (key.kind.isText) return RecordingDeleter.withDeleteLock { emptyText(key, automatic) }
        val act = when (val plan = RecordingDeleter.withDeleteLock { plan(key, automatic, listings) }) {
            is Plan.Keep -> return plan.reason
            is Plan.Act -> plan
        }
        val outcome = deleteDocuments(act.uris, automatic)
            ?: return KeptReason.FROZEN.also { RecordingDeleter.withDeleteLock { if (stillOurs(act.entry)) backInTrash(key) } }
        return RecordingDeleter.withDeleteLock { settle(act, outcome, cascaded) }
    }

    /**
     * Review M1: the leftover sidecars (the Drive folder's, and any in the device folder) of the names whose data went, from ONE bounded
     * listing per folder for the whole batch. A folder that does not list keeps its sidecars (logged), never a retry loop.
     */
    private suspend fun cleanLibrarySidecars(names: List<String>, automatic: Boolean, listings: TrashListings) {
        if (names.isEmpty()) return
        val wanted = names.flatMap(TrashListings::sidecarNames).toSet()
        val prefs = AppPreferences(context)
        val folders = listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri()).mapNotNull(TrashDocs::treeRoot)
        val uris = folders.flatMap { folder ->
            val listed = listings.children(folder) ?: return@flatMap emptyList<Uri>().also { log.line(SafeLine.of(TrashFileLines.SIDECARS_NOT_MOVED, Arg.count(names.size))) }
            listed.byName.filterKeys { it in wanted }.values.filter { (TrashDocs.meta(context, it) as? TrashDocs.Meta.Present)?.isDir == false }
        }
        if (uris.isNotEmpty()) deleteDocuments(uris, automatic)
    }

    /** F16: an automatic empty reads the freeze again right before the act; the user's own tap is never frozen. Null = frozen. */
    internal suspend fun deleteDocuments(uris: List<Uri>, automatic: Boolean, stillWanted: (() -> Boolean)? = null): RecordingDeleter.DeleteOutcome? {
        if (automatic && FreezeGate.holds(context, FrozenConsumer.TRASH_EMPTY)) return null
        if (uris.isEmpty()) return RecordingDeleter.DeleteOutcome(deleted = false, survivors = emptyList())
        // recordPending = false: the trash entry (EMPTYING) is the journal; a pending-delete row would let the deleter's drain finish
        // it by NAME, which could reach a same-named file that is not the one the user trashed.
        // [stillWanted] is asked under the deleter's own lock, right before the files go (the low-space path holds no journal state).
        return RecordingDeleter.deleteCopies(context, uris, recordPending = false, stillWanted = stillWanted, by = DeletedBy.TRASH)
    }

    private suspend fun plan(key: TrashKey, automatic: Boolean, listings: TrashListings): Plan {
        val e = runCatchingSuspend { store.find(key) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return Plan.Keep(KeptReason.FAILED) }
            ?: return Plan.Keep(KeptReason.BUSY)
        if (e.state != TrashState.IN_TRASH && e.state != TrashState.EMPTYING) return Plan.Keep(KeptReason.BUSY)
        val row = runCatchingSuspend { catalog().findByName(e.displayName) }.getOrElse { log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it))); return Plan.Keep(KeptReason.UNKNOWN) }
        val uris = ArrayList<Uri>()
        // The phone copy: gone, here and still the file that was trashed, or unknown (F9: unreachable only matters when it is unknown).
        val local = e.currentLocalUri()?.let(Uri::parse)
        var planned = e
        var fileLeft = false
        if (local != null) {
            when (val c = localCopy(e, local, listings)) {
                Copy.Gone -> Unit
                is Copy.Here -> if (matches(c.meta, e.localSize, e.localModified)) { uris += c.uri; planned = c.entry } else return Plan.Keep(KeptReason.UNKNOWN)
                Copy.BackInLibrary -> return Plan.Keep(KeptReason.UNKNOWN).also { toRestore(e) }
                Copy.Unknown -> when {
                    TrashDocs.holdsGrant(context, local) -> return Plan.Keep(KeptReason.UNKNOWN)
                    automatic -> return Plan.Keep(KeptReason.FOLDER_UNREACHABLE)
                    else -> fileLeft = true // F9, the user's own Delete permanently: the data goes, the file stays in the old folder
                }
            }
        }
        for (raw in e.sidecarList()) {
            when (TrashDocs.meta(context, Uri.parse(raw))) {
                is TrashDocs.Meta.Present -> { uris += Uri.parse(raw) }
                TrashDocs.Meta.Missing -> Unit
                TrashDocs.Meta.Unknown -> if (TrashDocs.holdsGrant(context, Uri.parse(raw)) || automatic) return Plan.Keep(KeptReason.UNKNOWN)
            }
        }
        // The Drive copy: never deleted unless it is still the file that was trashed and the library does not hold it again (F6).
        var giveBack = false
        val drive = e.driveUri?.let(Uri::parse)
        if (drive != null) when (val m = TrashDocs.meta(context, drive)) {
            TrashDocs.Meta.Missing -> Unit
            TrashDocs.Meta.Unknown -> return Plan.Keep(KeptReason.UNKNOWN) // F8: "Waiting for Drive"
            // In the library again (a rollback re-adopted it): nothing is emptied; the drain restores the rest of the entry onto that row.
            is TrashDocs.Meta.Present -> when {
                // Review M5: never left EMPTYING (which the rollback walk does not handle): IN_TRASH again, and the caller restores it.
                inLibrary(row, drive) -> return Plan.Keep(KeptReason.DRIVE_CHANGED).also { if (e.state == TrashState.EMPTYING) backInTrash(key) }
                !matches(m, e.driveSize, e.driveModified) -> { giveBack = true }
                else -> { uris += drive }
            }
        }
        if (automatic && FreezeGate.holds(context, FrozenConsumer.TRASH_EMPTY)) return Plan.Keep(KeptReason.FROZEN)
        // The copy was found elsewhere than the entry said (a move that did not answer): the entry points at it before anything is deleted.
        if (planned != e) runCatchingSuspend { store.put(planned) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return Plan.Keep(KeptReason.FAILED) }
        if (e.state == TrashState.IN_TRASH && !runCatchingSuspend { store.setState(key, TrashState.EMPTYING, clock()) }.getOrDefault(false)) {
            return Plan.Keep(KeptReason.BUSY)
        }
        // Read back: the EMPTYING mark must be on the entry that was planned, not on one written again under the same key meanwhile.
        if (!stillOurs(planned)) return Plan.Keep(KeptReason.BUSY)
        return Plan.Act(planned, uris, giveBack, fileLeft)
    }

    /**
     * The phone copy. MISSING where the entry says needs more (BabApps #557, review H2): the name is looked for in BOTH the trash folder
     * and its parent, listed fresh. Gone only when both list in full without it. Anything else is unknown.
     */
    internal fun localCopy(e: TrashEntry, uri: Uri, listings: TrashListings): Copy = when (val m = TrashDocs.meta(context, uri)) {
        is TrashDocs.Meta.Present -> Copy.Here(uri, m, e)
        TrashDocs.Meta.Unknown -> Copy.Unknown
        TrashDocs.Meta.Missing -> when (val w = listings.locate(e)) {
            is TrashListings.Where.InTrash -> Copy.Here(w.uri, w.meta, e.copy(localPlacement = LocalPlacement.MOVED, trashLocalUri = w.uri.toString()))
            is TrashListings.Where.InParent ->
                if (e.localPlacement == LocalPlacement.MOVED) Copy.BackInLibrary else Copy.Here(w.uri, w.meta, e.copy(origLocalUri = w.uri.toString()))
            TrashListings.Where.Gone -> Copy.Gone
            TrashListings.Where.Unknown -> Copy.Unknown
        }
    }

    /** A moved copy is back in its library folder: a restore that landed. RESTORING, which nothing empties; the drain finishes it. */
    internal suspend fun toRestore(e: TrashEntry) {
        runCatchingSuspend { store.setState(e.key(), TrashState.RESTORING, clock()) }.onFailure { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))) }
    }

    private suspend fun settle(act: Plan.Act, outcome: RecordingDeleter.DeleteOutcome, cascaded: MutableList<String>): KeptReason? {
        val e = act.entry
        val key = e.key()
        // The lock was released for the delete: the exact entry must still be the one planned and still EMPTYING, or nothing more is
        // done (no cascade, no removal, no state change).
        if (!stillOurs(e)) return KeptReason.BUSY.also { log.line(SafeLine.of(TrashFileLines.EMPTY_KEPT, Arg.code(KeptReason.BUSY))) }
        // A held call (a merge or un-merge works on it) is not deleted: kept, never read as "every copy is gone".
        if (outcome.survivors.isNotEmpty() || outcome.failed || outcome.held.isNotEmpty()) {
            backInTrash(key)
            return when {
                outcome.survivors.any { it.unknown } -> KeptReason.UNKNOWN
                outcome.held.isNotEmpty() && outcome.survivors.isEmpty() && !outcome.failed -> KeptReason.HELD
                else -> KeptReason.FAILED
            }
        }
        if (act.giveBack) return giveBack(e)
        // Every copy is gone. The data goes only when no catalog row holds the name (a partial trash, U9, kept the Drive copy listed).
        // From here on the files are gone: a failed step keeps the entry EMPTYING (the call stays hidden, the drain runs the rest
        // again) and is told as FINISHING, never as "nothing changed" (review H1).
        val row = runCatchingSuspend { catalog().findByName(e.displayName) }.getOrElse {
            log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it)))
            return KeptReason.FINISHING // stays EMPTYING: the drain finishes the cascade
        }
        // A later trash of the same name (its own trashedAt, its own entry) still needs the name's data: the cascade waits for the last.
        val laterTrash = runCatchingSuspend { store.entriesFor(e.displayName) }.getOrElse {
            log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it)))
            return KeptReason.FINISHING // stays EMPTYING: the drain finishes it
        }.any { it.kind == TrashKind.RECORDING && it.trashedAt != e.trashedAt }
        // An entry that hides nothing (a partial trash, an adopted orphan) never takes the name's data: that data is in the library.
        if (row == null && !laterTrash && e.hidesName) {
            // Review H1: a step of the cascade that failed (a busy or locked transcripts.db) leaves the transcript, notes or summary of
            // a call deleted for good. The entry, which hides the name, stays EMPTYING and the drain runs the cascade again.
            if (!TranscriptCascade.deleteFor(context, listOf(e.displayName), CascadeReason.USER_DELETE)) {
                log.line(SafeLine.of(TrashFileLines.CASCADE_FAILED))
                return KeptReason.FINISHING
            }
            // Review M6: a Drive document of this call that landed untracked (an upload while the trash was unreadable) must not be
            // seeded back as a new call once the name is free.
            TrashTombstones.record(context, e.displayName, clock())?.let { log.line(SafeLine.of(TrashFileLines.TOMBSTONE_FAILED, Arg.cls(it))) }
            cascaded += e.displayName
            log.line(SafeLine.of(TrashFileLines.CASCADE_DONE, Arg.count(1)))
        }
        runCatchingSuspend { store.remove(key) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return KeptReason.FINISHING }
        if (act.fileLeft) log.line(SafeLine.of(TrashFileLines.EMPTY_FILE_LEFT))
        return null
    }

    /** F6: the Drive copy stays and is listed again with its data; the entry goes (it is no longer what the user trashed). */
    private suspend fun giveBack(e: TrashEntry): KeptReason {
        val key = e.key()
        val done = runCatchingSuspend {
            val existing = catalog().findByName(e.displayName)
            if (existing == null) {
                val saved = TrashCatalogRow.decode(e.catalogJson)
                    ?: RecordingEntry(e.displayName, lastModified = e.driveModified ?: 0L, origin = RecordingOrigin.UNKNOWN)
                catalog().upsert(saved.copy(localUri = null, localSizeBytes = null, driveUri = e.driveUri, driveSizeBytes = e.driveSize))
            }
            store.remove(key)
        }
        if (done.isSuccess) TrashRedirty.run(context, e.displayName, clock()) // review M4: the given-back call's sidecars catch up
        if (done.isFailure) {
            log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(done.exceptionOrNull()!!)))
            return KeptReason.FAILED
        }
        log.line(SafeLine.of(TrashFileLines.EMPTY_GAVE_BACK))
        return KeptReason.DRIVE_CHANGED
    }

    private suspend fun emptyText(key: TrashKey, automatic: Boolean): KeptReason? {
        if (automatic && FreezeGate.holds(context, FrozenConsumer.TRASH_EMPTY)) return KeptReason.FROZEN
        return runCatchingSuspend { TextTrash.deleteForever(context, key) }.fold(
            onSuccess = { if (it) null else KeptReason.BUSY },
            onFailure = { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); KeptReason.FAILED },
        )
    }

    /**
     * Whether the exact entry this empty planned (name, kind AND trashedAt) still exists and is still EMPTYING. A failed read is "no":
     * nothing is removed on a guess. A later trash of the same name has its own trashedAt, so it is another entry and never touched.
     */
    private suspend fun stillOurs(planned: TrashEntry): Boolean {
        val now = runCatchingSuspend { store.find(planned.key()) }.getOrNull() ?: return false
        return now.trashedAt == planned.trashedAt && now.state == TrashState.EMPTYING
    }

    private suspend fun backInTrash(key: TrashKey) {
        runCatchingSuspend { store.setState(key, TrashState.IN_TRASH, clock()) }.onFailure { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))) }
    }

    internal fun matches(m: TrashDocs.Meta.Present, size: Long?, modified: Long?): Boolean =
        size != null && m.size == size && (modified == null || m.modified == modified)

    private fun inLibrary(row: RecordingEntry?, drive: Uri): Boolean =
        row?.driveUri?.let { RecordingDeleter.keyOf(Uri.parse(it)) == RecordingDeleter.keyOf(drive) } == true

    private fun catalog() = RecordingDatabase.get(context).recordingDao()
}
