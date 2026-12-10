/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.trash

import android.net.Uri
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.transcripts.db.TrashTotals
import com.baba.callvault.data.trash.DeleteDefault
import com.baba.callvault.data.trash.EmptyOutcome
import com.baba.callvault.data.trash.FreeSpaceOutcome
import com.baba.callvault.data.trash.RecordingTrash
import com.baba.callvault.data.trash.RestoreOutcome
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.data.trash.TrashOutcome
import com.baba.callvault.data.trash.TrashSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

const val DAY: Long = TrashEntry.DAY_MS

fun entry(
    name: String,
    trashedAt: Long,
    keepDays: Int = 30,
    kind: TrashKind = TrashKind.RECORDING,
    state: TrashState = TrashState.IN_TRASH,
    bytes: Long = 1_000,
    driveUri: String? = null,
) = TrashEntry(
    displayName = name, kind = kind, state = state, hidesName = true, trashedAt = trashedAt, keepDays = keepDays,
    localPlacement = LocalPlacement.MOVED, origLocalUri = "content://a/$name", localParentUri = "content://a",
    trashLocalUri = "content://a/t/$name", localSize = bytes, localModified = 1L, driveUri = driveUri, driveSize = null,
    driveModified = null, sidecarUris = "", catalogJson = null, label = name, appKey = null, durationMs = 60_000L, bytes = bytes,
    lastTryAt = 0L,
)

class FakeTrashSettings(var keep: Int = 30, var default: DeleteDefault = DeleteDefault.ASK) : TrashSettings {
    override fun keepDays() = keep
    override fun setKeepDays(days: Int) { require(days in TrashSettings.KEEP_CHOICES); keep = days }
    override fun deleteDefault() = default
    override fun setDeleteDefault(value: DeleteDefault) { default = value }
}

/** A fake [RecordingTrash]: entries in a flow; each act returns what the test queued and records what it was asked. */
class FakeRecordingTrash(initial: List<TrashEntry> = emptyList()) : RecordingTrash {
    val entries = MutableStateFlow(initial)
    var restoreAnswer: (List<TrashKey>) -> RestoreOutcome = { RestoreOutcome(emptyMap()) }
    var deleteAnswer: (List<TrashKey>) -> EmptyOutcome = { EmptyOutcome(it, emptyMap()) }
    var emptyAllAnswer: () -> EmptyOutcome = { EmptyOutcome.NOTHING }
    var throwOnAct: Throwable? = null
    /** A Room error from the observing queries (a damaged or locked database). */
    var throwOnObserve: Throwable? = null
    val restored = mutableListOf<List<TrashKey>>()
    val deletedForever = mutableListOf<List<TrashKey>>()
    var emptyAllCalls = 0
    val dueAsked = mutableListOf<Int>()

    private fun maybeThrow() { throwOnAct?.let { throw it } }

    override suspend fun trash(items: List<RecordingItem>, stillWanted: (() -> Boolean)?) = TrashOutcome.NOTHING
    override suspend fun trashCopies(displayName: String, uris: List<Uri>, hidesName: Boolean, stillWanted: (() -> Boolean)?) = TrashOutcome.NOTHING
    override suspend fun restore(keys: List<TrashKey>): RestoreOutcome { restored += keys; maybeThrow(); return restoreAnswer(keys) }
    override suspend fun deleteForever(keys: List<TrashKey>): EmptyOutcome { deletedForever += keys; maybeThrow(); return deleteAnswer(keys) }
    override suspend fun emptyAll(): EmptyOutcome { emptyAllCalls++; maybeThrow(); return emptyAllAnswer() }
    override suspend fun emptyExpired(now: Long) = EmptyOutcome.NOTHING
    override suspend fun freeSpaceForRecording(needBytes: Long) = FreeSpaceOutcome(0, emptyList(), true)
    override suspend fun drain() = 0
    override fun observeEntries(): Flow<List<TrashEntry>> =
        throwOnObserve?.let { e -> kotlinx.coroutines.flow.flow { throw e } } ?: entries
    override fun observeTotals(): Flow<TrashTotals> =
        throwOnObserve?.let { e -> kotlinx.coroutines.flow.flow { throw e } } ?: entries.map { l -> TrashTotals(l.size, l.sumOf { it.bytes }) }
    override suspend fun dueIfKeepDays(newKeepDays: Int, now: Long): List<TrashEntry> {
        dueAsked += newKeepDays
        if (newKeepDays <= TrashSettings.KEEP_OFF) return emptyList()
        return entries.value.filter { it.state == TrashState.IN_TRASH && it.trashedAt + minOf(it.keepDays, newKeepDays) * DAY <= now }
    }
}
