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
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashTotals
import kotlinx.coroutines.flow.Flow

/**
 * PART A owns this file (docs/dev-notes/2026-12-10-trash-contracts.md). The storage reads are real (Phase 0); every file operation
 * is a TODO that throws, for part A to fill test-first.
 *
 * Moves go to `<device folder>/.CallVault trash/` (with a `.nomedia`, via [TrashFolder]) with DocumentsContract.moveDocument on the
 * same provider; a provider that cannot move, or a trash folder that cannot be made, marks the copy in place (F4, F5). Never
 * copy-then-delete. The Drive copy is never written to: only marked.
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
    internal var freedNotice: (Long) -> Unit = { }

    override suspend fun trash(items: List<RecordingItem>, stillWanted: (() -> Boolean)?): TrashOutcome =
        throw NotImplementedError("#539 part A: RecordingTrashImpl.trash")

    override suspend fun trashCopies(displayName: String, uris: List<Uri>, hidesName: Boolean, stillWanted: (() -> Boolean)?): TrashOutcome =
        throw NotImplementedError("#539 part A: RecordingTrashImpl.trashCopies")

    override suspend fun restore(keys: List<TrashKey>): RestoreOutcome =
        throw NotImplementedError("#539 part A: RecordingTrashImpl.restore")

    override suspend fun deleteForever(keys: List<TrashKey>): EmptyOutcome =
        throw NotImplementedError("#539 part A: RecordingTrashImpl.deleteForever")

    override suspend fun emptyAll(): EmptyOutcome =
        throw NotImplementedError("#539 part A: RecordingTrashImpl.emptyAll")

    override suspend fun emptyExpired(now: Long): EmptyOutcome =
        throw NotImplementedError("#539 part A: RecordingTrashImpl.emptyExpired")

    override suspend fun freeSpaceForRecording(needBytes: Long): FreeSpaceOutcome =
        throw NotImplementedError("#539 part A: RecordingTrashImpl.freeSpaceForRecording")

    override suspend fun drain(): Int =
        throw NotImplementedError("#539 part A: RecordingTrashImpl.drain")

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
