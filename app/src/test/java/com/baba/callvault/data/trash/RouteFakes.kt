/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.net.Uri
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashTotals
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** #539 part B test fakes: the two trash settings. */
class RouteFakeSettings(var keep: Int = TrashSettings.DEFAULT_KEEP_DAYS, var default: DeleteDefault = DeleteDefault.ASK) : TrashSettings {
    override fun keepDays(): Int = keep
    override fun setKeepDays(days: Int) { keep = days }
    override fun deleteDefault(): DeleteDefault = default
    override fun setDeleteDefault(value: DeleteDefault) { default = value }

    companion object {
        val OFF get() = RouteFakeSettings(keep = TrashSettings.KEEP_OFF)
    }
}

/** #539 part B test fake of part A's [RecordingTrash]: records every call and answers what the test sets. */
class RouteFakeTrash : RecordingTrash {
    val trashCalls = mutableListOf<List<String>>()
    data class CopiesCall(val name: String, val uris: List<Uri>, val hidesName: Boolean)
    val copiesCalls = mutableListOf<CopiesCall>()
    val restoreCalls = mutableListOf<List<TrashKey>>()
    var answer: (List<String>) -> TrashOutcome = { names -> TrashOutcome(names, emptyList(), emptyList(), failed = false) }
    var restoreAnswer: (TrashKey) -> RestoreResult = { RestoreResult.Restored() }
    var throwOnTrash: Throwable? = null
    /** The RECORDING entries the fake holds, as part A keys them; each trash adds one per trashed name at the next millisecond. */
    val keys = mutableListOf<TrashKey>()
    private var clock = 1_000L

    fun keysOf(name: String): List<TrashKey> = keys.filter { it.displayName == name }

    private fun keep(outcome: TrashOutcome): TrashOutcome {
        outcome.trashed.forEach { keys += TrashKey(it, com.baba.callvault.data.transcripts.db.TrashKind.RECORDING, ++clock) }
        return outcome
    }

    /** Review M4: journals each name's entry (as part A does before the catalog drop), THEN throws [throwOnTrash]. */
    var journalBeforeThrow = false

    override suspend fun trash(items: List<RecordingItem>, stillWanted: (() -> Boolean)?): TrashOutcome {
        if (journalBeforeThrow) items.forEach { keys += TrashKey(it.displayName, com.baba.callvault.data.transcripts.db.TrashKind.RECORDING, ++clock) }
        throwOnTrash?.let { throw it }
        if (stillWanted != null && !stillWanted()) return TrashOutcome.NOT_WANTED
        val names = items.map { it.displayName }
        trashCalls += names
        return keep(answer(names))
    }

    override suspend fun trashCopies(displayName: String, uris: List<Uri>, hidesName: Boolean, stillWanted: (() -> Boolean)?): TrashOutcome {
        throwOnTrash?.let { throw it }
        if (stillWanted != null && !stillWanted()) return TrashOutcome.NOT_WANTED
        copiesCalls += CopiesCall(displayName, uris, hidesName)
        return keep(answer(listOf(displayName)))
    }

    override suspend fun restore(keys: List<TrashKey>): RestoreOutcome {
        restoreCalls += keys
        return RestoreOutcome(keys.associateWith(restoreAnswer))
    }

    override suspend fun deleteForever(keys: List<TrashKey>): EmptyOutcome = error("not used by part B")
    override suspend fun emptyAll(): EmptyOutcome = error("not used by part B")
    override suspend fun emptyExpired(now: Long): EmptyOutcome = error("not used by part B")
    override suspend fun freeSpaceForRecording(needBytes: Long): FreeSpaceOutcome = error("not used by part B")
    override suspend fun drain(): Int = 0
    override fun observeEntries(): Flow<List<TrashEntry>> = flowOf(emptyList())
    override fun observeTotals(): Flow<TrashTotals> = flowOf(TrashTotals(0, 0L))
    override suspend fun dueIfKeepDays(newKeepDays: Int, now: Long): List<TrashEntry> = emptyList()
}
