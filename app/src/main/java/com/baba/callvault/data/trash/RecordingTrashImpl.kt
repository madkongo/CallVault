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
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.transcripts.db.TrashTotals
import com.baba.callvault.system.storage.WaitingPolicy
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashFileLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * PART A owns this file (docs/dev-notes/2026-12-10-trash-contracts.md). The trash's file operations: [TrashPut] (trash), [TrashRestore]
 * (restore), [TrashEmpty] (empty), and here the timed empty, the low-space empty (F13) and the drain (F1, F2, A10, the rollback walk).
 *
 * Moves go to `<device folder>/.CallVault trash/` (with a `.nomedia`, via [TrashFolder]) with DocumentsContract.moveDocument on the
 * same provider; a provider that cannot move, or a trash folder that cannot be made, marks the copy in place (F4, F5). Never
 * copy-then-delete. The Drive copy is never written to: only marked. Every act runs non-cancellable on IO: leaving the screen cannot
 * stop it halfway.
 */
class RecordingTrashImpl(
    private val context: Context,
    private val store: TrashStore,
    private val settings: TrashSettings,
) : RecordingTrash {

    /** Seams for the tests (part A); production keeps the defaults. */
    internal var clock: () -> Long = System::currentTimeMillis
    internal var freeBytes: () -> Long = { com.baba.callvault.system.storage.FreeSpaceMonitor.freeBytes(context) }
    internal var onPhoneVolume: () -> Boolean = { com.baba.callvault.system.storage.FreeSpaceMonitor.folderOnPhoneStorage(context) }
    /** Whether one document is on the measured volume (review H1: the low-space step takes only those). */
    internal var onPhoneVolumeUri: (String) -> Boolean = { uri -> uri.isNotBlank() && com.baba.callvault.system.storage.FreeSpacePolicy.folderOnPhoneStorage(uri) }
    internal var freedNotice: (Long) -> Unit = { bytes -> TrashNotice.freed(context, bytes) }

    private val log = TrashLog(context)
    private val put by lazy { TrashPut(context, store, ::keepDaysForNew) { clock() } }
    private val restorer by lazy { TrashRestore(context, store) { clock() } }
    private val emptier by lazy { TrashEmpty(context, store) { clock() } }
    private val freeSpace by lazy { TrashFreeSpace(context, store, emptier) { clock() } }
    private val drainer by lazy { TrashDrain(context, store, put, restorer, emptier, this) { clock() } }

    /** The keep time a new entry gets. Off or unreadable (a race with the setting): the default, never 0 (a stored 0 never happens). */
    private fun keepDaysForNew(): Int =
        runCatching { settings.keepDays() }.getOrNull()?.takeIf { it > TrashSettings.KEEP_OFF } ?: TrashSettings.DEFAULT_KEEP_DAYS

    /** The current keep setting for the due date; null when Off or unreadable (then each entry keeps its own; Off empties nothing early). */
    private fun currentKeepDays(): Int? = runCatching { settings.keepDays() }.getOrNull()?.takeIf { it > TrashSettings.KEEP_OFF }

    override suspend fun trash(items: List<RecordingItem>, stillWanted: (() -> Boolean)?): TrashOutcome = act {
        if (items.isEmpty()) return@act TrashOutcome.NOTHING
        val r = put.trashItems(items) { isStillWanted(stillWanted) } ?: return@act TrashOutcome.NOT_WANTED
        afterTrash(r)
    }

    override suspend fun trashCopies(displayName: String, uris: List<Uri>, hidesName: Boolean, stillWanted: (() -> Boolean)?): TrashOutcome = act {
        if (uris.isEmpty()) return@act TrashOutcome.NOTHING
        val r = put.trashUris(displayName, uris.distinct(), hidesName) { isStillWanted(stillWanted) } ?: return@act TrashOutcome.NOT_WANTED
        afterTrash(r)
    }

    /**
     * The worker runs once after a trash that moved a phone copy (F13 runs from there, never here: a call may be starting), and after
     * one that kept or failed a name (review M2): a MOVING entry is then looked at again soon, not at the next daily run.
     */
    private fun afterTrash(r: TrashPut.PutResult): TrashOutcome {
        if (r.movedAny || r.outcome.survivors.isNotEmpty() || r.outcome.failed) TrashEmptyWorker.runOnce(context)
        return r.outcome
    }

    override suspend fun restore(keys: List<TrashKey>): RestoreOutcome = act {
        RestoreOutcome(keys.distinct().associateWith { key -> restoreOne(key) })
    }

    internal suspend fun restoreOne(key: TrashKey): RestoreResult {
        if (key.kind.isText) {
            return runCatchingSuspend { RecordingDeleter.withDeleteLock { TextTrash.restore(context, key) } }
                .getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); RestoreResult.Unknown }
        }
        return RecordingDeleter.withDeleteLock {
            val e = runCatchingSuspend { store.find(key) }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return@withDeleteLock RestoreResult.Unknown }
                ?: return@withDeleteLock RestoreResult.NotInTrash
            restorer.restore(e)
        }
    }

    /** The user's own tap: never frozen (F16). */
    override suspend fun deleteForever(keys: List<TrashKey>): EmptyOutcome = act {
        rollBack(emptier.emptyKeys(keys.distinct(), automatic = false, trigger = TrashOp.USER_TAP))
    }

    override suspend fun emptyAll(): EmptyOutcome = act {
        val keys = runCatchingSuspend { store.all() }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return@act EmptyOutcome.NOTHING }
            .filter { it.state == TrashState.IN_TRASH }.map { it.key() }
        rollBack(emptier.emptyKeys(keys, automatic = false, trigger = TrashOp.USER_TAP))
    }

    override suspend fun emptyExpired(now: Long): EmptyOutcome = act {
        val all = runCatchingSuspend { store.all() }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return@act EmptyOutcome.NOTHING }
        val current = currentKeepDays()
        val due = all.filter { it.state == TrashState.IN_TRASH && dueAt(it, current) <= now }.map { it.key() }
        if (due.isEmpty()) return@act EmptyOutcome.NOTHING
        if (FreezeGate.holds(context, FrozenConsumer.TRASH_EMPTY)) {
            log.line(SafeLine.of(TrashFileLines.FROZEN, Arg.code(TrashOp.TIMED)))
            return@act EmptyOutcome(emptyList(), due.associateWith { KeptReason.FROZEN })
        }
        rollBack(emptier.emptyKeys(due, automatic = true, trigger = TrashOp.TIMED))
    }

    /**
     * Review M5: an empty that found the entry's Drive copy back in the library (a rollback to a build without the trash re-adopted
     * it) stops, and the entry is restored right away: the call never stays hidden behind a trash entry the library contradicts.
     */
    internal suspend fun rollBack(outcome: EmptyOutcome): EmptyOutcome {
        outcome.kept.filterValues { it == KeptReason.DRIVE_CHANGED }.keys.forEach { restoreOne(it) }
        return outcome
    }

    /** Design correction 3: due at `trashedAt + min(entry.keepDays, current)` days; with the trash Off, at the entry's own keep time. */
    private fun dueAt(e: TrashEntry, current: Int?): Long = e.trashedAt + (current?.let { minOf(e.keepDays, it) } ?: e.keepDays) * TrashEntry.DAY_MS

    /**
     * F13 after review H1: only when free space is below the recorder's line ([WaitingPolicy.MIN_FREE_BYTES], where a waiting call is
     * refused) plus [needBytes], and only when the recording folder is on the measured volume. Then only trash whose phone copy is ON
     * that volume ([onPhoneVolumeUri]), oldest first, one at a time, stopping once above the line; nothing eligible empties nothing.
     * Only the phone copy and its phone sidecars go ([TrashFreeSpace]): never a Drive copy, never text. The bytes reported are those
     * actually freed. One always-on line, and the user is told ([TrashNotice]) when anything was freed.
     */
    override suspend fun freeSpaceForRecording(needBytes: Long): FreeSpaceOutcome = act {
        if (FreezeGate.holds(context, FrozenConsumer.TRASH_EMPTY)) return@act skipped(TrashSkip.FROZEN)
        if (!onPhoneVolume()) return@act skipped(TrashSkip.OTHER_VOLUME)
        val target = WaitingPolicy.MIN_FREE_BYTES + needBytes.coerceAtLeast(0L)
        var free = freeBytes()
        if (free < 0L) return@act skipped(TrashSkip.FREE_UNREADABLE)
        if (free >= target) return@act FreeSpaceOutcome(0L, emptyList(), enough = true)
        val oldest = runCatchingSuspend { store.oldestWithPhoneCopy() }.getOrElse { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))); return@act FreeSpaceOutcome(0L, emptyList(), false) }
            .filter { e -> e.currentLocalUri()?.let(onPhoneVolumeUri) == true }
        if (oldest.isEmpty()) return@act skipped(TrashSkip.NOTHING_ON_VOLUME)
        val listings = TrashListings(context)
        val emptied = ArrayList<TrashKey>()
        var freed = 0L
        for (e in oldest) {
            val bytes = freeSpace.freePhoneCopy(e.key(), listings, onPhoneVolumeUri)
            if (bytes > 0L) {
                emptied += e.key()
                freed += bytes
            }
            free = freeBytes()
            if (free >= target) break
        }
        val enough = free >= target
        if (emptied.isNotEmpty()) {
            log.line(SafeLine.of(TrashFileLines.LOW_SPACE_FREED, Arg.count(emptied.size), Arg.bytes(freed), Arg.flag(enough), Arg.line(com.baba.callvault.data.recordings.RemovedStamps.of(emptied.map { it.displayName }))))
            runCatchingSuspend { freedNotice(freed) }.onFailure { log.line(SafeLine.of(TrashFileLines.NOTICE_NOT_SHOWN, Arg.cls(it))) }
        }
        FreeSpaceOutcome(freed, emptied, enough)
    }

    private fun skipped(why: TrashSkip): FreeSpaceOutcome {
        log.line(SafeLine.of(TrashFileLines.LOW_SPACE_SKIPPED, Arg.code(why)))
        return FreeSpaceOutcome(0L, emptyList(), enough = false)
    }

    /** App start and the worker: see [TrashDrain]. Returns how many entries it finished. */
    override suspend fun drain(): Int = act { drainer.drain() }

    private fun isStillWanted(stillWanted: (() -> Boolean)?): Boolean =
        stillWanted == null || runCatching(stillWanted).onFailure { log.line(SafeLine.of(TrashFileLines.STORE_FAILED, Arg.cls(it))) }.getOrDefault(false)

    /** Every act: on IO, non-cancellable (as the deleter). */
    private suspend fun <T> act(block: suspend () -> T): T = withContext(Dispatchers.IO + NonCancellable) { block() }

    override fun observeEntries(): Flow<List<TrashEntry>> = store.observeAll()

    override fun observeTotals(): Flow<TrashTotals> = store.observeTotals()

    /**
     * Contract rule (Phase 0, design correction): an entry is due at `trashedAt + min(entry.keepDays, current keep setting)` days.
     * Turning the trash Off stops NEW trashing only; entries already in the trash keep their own keep time (nothing is emptied by
     * a settings change without this confirm), so Off makes nothing due.
     */
    override suspend fun dueIfKeepDays(newKeepDays: Int, now: Long): List<TrashEntry> =
        if (newKeepDays <= TrashSettings.KEEP_OFF) emptyList()
        else store.all().filter {
            it.state == com.baba.callvault.data.transcripts.db.TrashState.IN_TRASH &&
                it.trashedAt + minOf(it.keepDays, newKeepDays) * TrashEntry.DAY_MS <= now
        }
}
