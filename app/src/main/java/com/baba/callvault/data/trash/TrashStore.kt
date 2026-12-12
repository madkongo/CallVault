/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import androidx.room.withTransaction
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.transcripts.db.TrashTotals
import kotlinx.coroutines.flow.Flow

/**
 * The trash's storage (Phase 0, real). SHARED CONTRACT: parts A, B and C read and write entries only through this; part D writes
 * text payloads through [com.baba.callvault.data.transcripts.db.TrashDao] directly, INSIDE the text deleter's own transaction.
 *
 * Every read throws on a database failure; callers decide (a destructive caller treats a throw as UNKNOWN and does nothing).
 */
interface TrashStore {
    suspend fun put(entry: TrashEntry)

    suspend fun find(key: TrashKey): TrashEntry?

    suspend fun entriesFor(displayName: String): List<TrashEntry>

    suspend fun all(): List<TrashEntry>

    fun observeAll(): Flow<List<TrashEntry>>

    suspend fun inState(state: TrashState): List<TrashEntry>

    suspend fun dueAt(now: Long): List<TrashEntry>

    suspend fun oldestWithPhoneCopy(): List<TrashEntry>

    /** False when the entry no longer exists (another step finished it): the caller stops. */
    suspend fun setState(key: TrashKey, state: TrashState, now: Long): Boolean

    /** Removes the entry AND its text payload (if any) in one transaction. True when an entry was removed. */
    suspend fun remove(key: TrashKey): Boolean

    suspend fun totals(): TrashTotals

    fun observeTotals(): Flow<TrashTotals>

    /** Runs [block] in one transcripts.db transaction (a journal write and a catalog-independent row change together). */
    suspend fun <T> inTransaction(block: suspend () -> T): T
}

/** [TrashStore] over transcripts.db v16. */
class RoomTrashStore(private val db: TranscriptDatabase) : TrashStore {

    private val dao get() = db.trashDao()

    override suspend fun put(entry: TrashEntry) = dao.put(entry)

    override suspend fun find(key: TrashKey): TrashEntry? = dao.find(key.displayName, key.kind, key.trashedAt)

    override suspend fun entriesFor(displayName: String): List<TrashEntry> = dao.entriesFor(displayName)

    override suspend fun all(): List<TrashEntry> = dao.all()

    override fun observeAll(): Flow<List<TrashEntry>> = dao.observeAll()

    override suspend fun inState(state: TrashState): List<TrashEntry> = dao.inState(state)

    override suspend fun dueAt(now: Long): List<TrashEntry> = dao.dueAt(now)

    override suspend fun oldestWithPhoneCopy(): List<TrashEntry> = dao.oldestWithPhoneCopy()

    override suspend fun setState(key: TrashKey, state: TrashState, now: Long): Boolean =
        dao.setState(key.displayName, key.kind, key.trashedAt, state, now) > 0

    override suspend fun remove(key: TrashKey): Boolean = db.withTransaction {
        if (key.kind != TrashKind.RECORDING) dao.removeText(key.displayName, key.kind, key.trashedAt)
        dao.remove(key.displayName, key.kind, key.trashedAt) > 0
    }

    override suspend fun totals(): TrashTotals = dao.totals()

    override fun observeTotals(): Flow<TrashTotals> = dao.observeTotals()

    override suspend fun <T> inTransaction(block: suspend () -> T): T = db.withTransaction { block() }
}
