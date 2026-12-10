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
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingSidecars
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
 * 3. Under the lock again: only when every copy is proven gone, [TranscriptCascade.deleteFor] USER_DELETE runs, once, then the Drive
 *    sidecars go and the entry is dropped. A survivor puts the entry back IN_TRASH with its data.
 */
internal class TrashEmpty(private val context: Context, private val store: TrashStore, private val clock: () -> Long) {

    private val log = TrashLog(context)

    private sealed interface Plan {
        data class Keep(val reason: KeptReason) : Plan
        data class Act(val entry: TrashEntry, val uris: List<Uri>, val giveBack: Boolean) : Plan
    }

    /** Copy states, read under the bound. */
    private sealed interface Copy {
        data class Here(val meta: TrashDocs.Meta.Present) : Copy
        data object Gone : Copy
        data object Unknown : Copy
    }

    /** Empties [keys] one at a time. [automatic]: the timer, the low-space check or the drain; false: the user's own tap. */
    suspend fun emptyKeys(keys: List<TrashKey>, automatic: Boolean, trigger: TrashOp): EmptyOutcome {
        val emptied = ArrayList<TrashKey>()
        val kept = LinkedHashMap<TrashKey, KeptReason>()
        for (k in keys) {
            val r = emptyOne(k, automatic)
            if (r == null) emptied += k else kept[k] = r
        }
        if (keys.isNotEmpty()) log.line(SafeLine.of(TrashFileLines.EMPTIED, Arg.code(trigger), Arg.count(emptied.size), Arg.count(kept.size)))
        kept.values.toSet().forEach { log.line(SafeLine.of(TrashFileLines.EMPTY_KEPT, Arg.code(it))) }
        return EmptyOutcome(emptied, kept)
    }

    /** One entry; null when it is gone for good, else why it was kept. */
    suspend fun emptyOne(key: TrashKey, automatic: Boolean): KeptReason? {
        if (key.kind.isText) return RecordingDeleter.withDeleteLock { emptyText(key, automatic) }
        val act = when (val plan = RecordingDeleter.withDeleteLock { plan(key, automatic) }) {
            is Plan.Keep -> return plan.reason
            is Plan.Act -> plan
        }
        val outcome = deleteDocuments(act.uris, automatic)
            ?: return KeptReason.FROZEN.also { RecordingDeleter.withDeleteLock { if (stillOurs(act.entry)) backInTrash(key) } }
        return RecordingDeleter.withDeleteLock { settle(act, outcome) }
    }

    /** F16: an automatic empty reads the freeze again right before the act; the user's own tap is never frozen. Null = frozen. */
    private suspend fun deleteDocuments(uris: List<Uri>, automatic: Boolean): RecordingDeleter.DeleteOutcome? {
        if (automatic && FreezeGate.holds(context, FrozenConsumer.TRASH_EMPTY)) return null
        if (uris.isEmpty()) return RecordingDeleter.DeleteOutcome(deleted = false, survivors = emptyList())
        // recordPending = false: the trash entry (EMPTYING) is the journal; a pending-delete row would let the deleter's drain finish
        // it by NAME, which could reach a same-named file that is not the one the user trashed.
        return RecordingDeleter.deleteCopies(context, uris, recordPending = false)
    }

    private suspend fun plan(key: TrashKey, automatic: Boolean): Plan {
        val e = runCatchingSuspend { store.find(key) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return Plan.Keep(KeptReason.FAILED) }
            ?: return Plan.Keep(KeptReason.BUSY)
        if (e.state != TrashState.IN_TRASH && e.state != TrashState.EMPTYING) return Plan.Keep(KeptReason.BUSY)
        val row = runCatchingSuspend { catalog().findByName(e.displayName) }.getOrElse { log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it))); return Plan.Keep(KeptReason.UNKNOWN) }
        val uris = ArrayList<Uri>()
        // The phone copy: gone, here and still the file that was trashed, or unknown (F9: unreachable only matters when it is unknown).
        val local = e.currentLocalUri()?.let(Uri::parse)
        if (local != null) {
            when (val c = localCopy(e, local)) {
                Copy.Gone -> Unit
                is Copy.Here -> if (matches(c.meta, e.localSize, e.localModified)) { uris += local } else return Plan.Keep(KeptReason.UNKNOWN)
                Copy.Unknown -> when {
                    TrashDocs.holdsGrant(context, local) -> return Plan.Keep(KeptReason.UNKNOWN)
                    automatic -> return Plan.Keep(KeptReason.FOLDER_UNREACHABLE)
                    else -> Unit // F9, the user's own Delete permanently: the data goes, the file stays in the old folder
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
                inLibrary(row, drive) -> return Plan.Keep(KeptReason.DRIVE_CHANGED)
                !matches(m, e.driveSize, e.driveModified) -> { giveBack = true }
                else -> { uris += drive }
            }
        }
        if (automatic && FreezeGate.holds(context, FrozenConsumer.TRASH_EMPTY)) return Plan.Keep(KeptReason.FROZEN)
        if (e.state == TrashState.IN_TRASH && !runCatchingSuspend { store.setState(key, TrashState.EMPTYING, clock()) }.getOrDefault(false)) {
            return Plan.Keep(KeptReason.BUSY)
        }
        // Read back: the EMPTYING mark must be on the entry that was planned, not on one written again under the same key meanwhile.
        if (!stillOurs(e)) return Plan.Keep(KeptReason.BUSY)
        return Plan.Act(e, uris, giveBack)
    }

    /** The phone copy. MISSING needs a second proof (BabApps #557): its own folder lists without the name. Anything else is unknown. */
    private fun localCopy(e: TrashEntry, uri: Uri): Copy = when (val m = TrashDocs.meta(context, uri)) {
        is TrashDocs.Meta.Present -> Copy.Here(m)
        TrashDocs.Meta.Unknown -> Copy.Unknown
        TrashDocs.Meta.Missing -> {
            val root = e.localParentUri?.let(Uri::parse) ?: TrashDocs.treeRoot(uri)
            val folder = if (e.localPlacement == LocalPlacement.MOVED) root?.let { TrashDocs.children(context, it)?.byName?.get(TrashFolder.NAME) } else root
            val listed = folder?.let { TrashDocs.children(context, it) }
            if (listed != null && e.displayName !in listed.byName) Copy.Gone else Copy.Unknown
        }
    }

    private suspend fun settle(act: Plan.Act, outcome: RecordingDeleter.DeleteOutcome): KeptReason? {
        val e = act.entry
        val key = e.key()
        // The lock was released for the delete: the exact entry must still be the one planned and still EMPTYING, or nothing more is
        // done (no cascade, no removal, no state change).
        if (!stillOurs(e)) return KeptReason.BUSY.also { log.line(SafeLine.of(TrashFileLines.EMPTY_KEPT, Arg.code(KeptReason.BUSY))) }
        if (outcome.survivors.isNotEmpty() || outcome.failed) {
            backInTrash(key)
            return if (outcome.survivors.any { it.unknown }) KeptReason.UNKNOWN else KeptReason.FAILED
        }
        if (act.giveBack) return giveBack(e)
        // Every copy is gone. The data goes only when no catalog row holds the name (a partial trash, U9, kept the Drive copy listed).
        val row = runCatchingSuspend { catalog().findByName(e.displayName) }.getOrElse {
            log.line(SafeLine.of(TrashFileLines.CATALOG_FAILED, Arg.cls(it)))
            return KeptReason.FAILED // stays EMPTYING: the drain finishes the cascade
        }
        // A later trash of the same name (its own trashedAt, its own entry) still needs the name's data: the cascade waits for the last.
        val laterTrash = runCatchingSuspend { store.entriesFor(e.displayName) }.getOrElse {
            log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it)))
            return KeptReason.FAILED // stays EMPTYING: the drain finishes it
        }.any { it.kind == TrashKind.RECORDING && it.trashedAt != e.trashedAt }
        if (row == null && !laterTrash) {
            TranscriptCascade.deleteFor(context, listOf(e.displayName), CascadeReason.USER_DELETE)
            RecordingSidecars.deleteOrphanedFor(context, listOf(e.displayName))
            log.line(SafeLine.of(TrashFileLines.CASCADE_DONE, Arg.count(1)))
        }
        runCatchingSuspend { store.remove(key) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return KeptReason.FAILED }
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

    private fun matches(m: TrashDocs.Meta.Present, size: Long?, modified: Long?): Boolean =
        size != null && m.size == size && (modified == null || m.modified == modified)

    private fun inLibrary(row: RecordingEntry?, drive: Uri): Boolean =
        row?.driveUri?.let { RecordingDeleter.keyOf(Uri.parse(it)) == RecordingDeleter.keyOf(drive) } == true

    private fun catalog() = RecordingDatabase.get(context).recordingDao()
}
