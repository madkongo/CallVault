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
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashFileLines
import kotlinx.coroutines.runBlocking

/**
 * PART A, F13 after review H1: the low-space step frees space on ONE volume, so it takes only what is on that volume: an entry's
 * phone copy and its phone sidecars. Never the Drive copy and never any text (the entry stays in the trash with them; the timed
 * empty or the user decides those). The bytes counted are those of documents that answer MISSING after the delete.
 *
 * Nothing is journalled (an EMPTYING mark would let the drain finish a WHOLE empty). Instead the deleter asks, under its own lock
 * right before the delete, whether the entry is still exactly as planned: a restore in the gap makes it say no, and nothing goes.
 */
internal class TrashFreeSpace(
    private val context: Context,
    private val store: TrashStore,
    private val emptier: TrashEmpty,
    private val clock: () -> Long,
) {
    private val log = TrashLog(context)

    private class Plan(val entry: TrashEntry, val local: Uri, val docs: List<Pair<Uri, Long>>)

    /** Deletes [key]'s copies on the measured volume ([onVolume] says which URIs are). Returns the bytes actually freed (0: nothing). */
    suspend fun freePhoneCopy(key: TrashKey, listings: TrashListings, onVolume: (String) -> Boolean): Long {
        val plan = RecordingDeleter.withDeleteLock { plan(key, listings, onVolume) } ?: return 0L
        val outcome = emptier.deleteDocuments(plan.docs.map { it.first }, automatic = true, stillWanted = { unchanged(plan.entry) }) ?: return 0L
        if (!outcome.deleted) return 0L // not wanted any more (a restore came first), or nothing was deleted: nothing freed
        val survivors = outcome.survivors.map { it.uri.toString() }.toSet()
        val gone = plan.docs.filter { (uri, _) -> uri.toString() !in survivors && TrashDocs.meta(context, uri) == TrashDocs.Meta.Missing }
        if (gone.isEmpty()) return 0L
        RecordingDeleter.withDeleteLock { settle(plan, gone.map { it.first.toString() }.toSet(), gone.sumOf { it.second }) }
        return gone.sumOf { it.second }
    }

    private suspend fun plan(key: TrashKey, listings: TrashListings, onVolume: (String) -> Boolean): Plan? {
        val e = runCatchingSuspend { store.find(key) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return null } ?: return null
        if (e.state != TrashState.IN_TRASH) return null
        val raw = e.currentLocalUri()?.takeIf(onVolume) ?: return null
        val here = when (val c = emptier.localCopy(e, Uri.parse(raw), listings)) {
            is TrashEmpty.Copy.Here -> c.takeIf { emptier.matches(it.meta, e.localSize, e.localModified) } ?: return null
            TrashEmpty.Copy.BackInLibrary -> return null.also { emptier.toRestore(e) }
            TrashEmpty.Copy.Gone, TrashEmpty.Copy.Unknown -> return null
        }
        if (here.entry != e) runCatchingSuspend { store.put(here.entry) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return null }
        val sidecars = here.entry.sidecarList().filter(onVolume).mapNotNull { s ->
            (TrashDocs.meta(context, Uri.parse(s)) as? TrashDocs.Meta.Present)?.takeIf { !it.isDir }?.let { Uri.parse(s) to it.size.coerceAtLeast(0L) }
        }
        return Plan(here.entry, here.uri, listOf(here.uri to here.meta.size.coerceAtLeast(0L)) + sidecars)
    }

    /** Asked by the deleter under its lock: the entry is still exactly the one planned (no restore, no empty, no re-place meanwhile). */
    private fun unchanged(planned: TrashEntry): Boolean =
        runBlocking { runCatchingSuspend { store.find(planned.key()) }.getOrNull() } == planned

    /** The entry no longer holds what went: a gone phone copy leaves it with none (bytes down), so the Drive copy and text stay. */
    private suspend fun settle(plan: Plan, gone: Set<String>, freed: Long) {
        // Review M9: the files are already gone here; an entry that cannot be updated still points at them, which is said (a later
        // restore finds no copy and says FilesGone; the empty finds them gone).
        val now = runCatchingSuspend { store.find(plan.entry.key()) }
            .getOrElse { log.line(SafeLine.of(TrashFileLines.LOW_SPACE_ENTRY_STALE, Arg.cls(it))); return }
            ?: return
        if (now != plan.entry) return
        val localGone = plan.local.toString() in gone
        val updated = now.copy(
            localPlacement = if (localGone) LocalPlacement.NONE else now.localPlacement,
            origLocalUri = if (localGone) null else now.origLocalUri,
            trashLocalUri = if (localGone) null else now.trashLocalUri,
            sidecarUris = TrashEntry.joinSidecars(now.sidecarList().filter { it !in gone }),
            bytes = (now.bytes - freed).coerceAtLeast(0L),
            lastTryAt = clock(),
        )
        runCatchingSuspend { store.put(updated) }.onFailure { log.line(SafeLine.of(TrashFileLines.LOW_SPACE_ENTRY_STALE, Arg.cls(it))) }
    }
}
