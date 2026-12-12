/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import androidx.work.ExistingWorkPolicy
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.transcripts.db.TrashTextEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.interop.TextSidecarRefresh
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TextTrashLines

/**
 * PART D owns this file. The text trash (T1-T4): a transcript or summary delete writes its rows into `trash_text` and a TRANSCRIPT
 * or SUMMARY [com.baba.callvault.data.transcripts.db.TrashEntry] in the deleter's OWN transaction, before the rows go.
 *
 * - The payload is [TextTrashPayload]: the transcript row and its segments (what `transcriptDao().deleteFor` removes; speaker turns
 *   are not deleted by a transcript delete, so they are not in it), or the summary row.
 * - A transcribe-only import (T4) takes the same path: its transcript is the item, so it is exactly what the trash is for.
 * - The entry never hides a name (`hidesName = false`): the rows were moved out, so there is nothing left to hide.
 * - Restore re-inserts the rows, clears the #475 mark and re-dirties the `.md` in ONE transaction; a newer row of the same kind
 *   refuses it (F15) and changes nothing.
 * - A recording deleted for good takes its trashed text with it ([forgetFor], from the cascade, F14).
 */
object TextTrash {

    /** Queues the `.md` worker after a restore commits. A seam for tests; WorkManager in the app. */
    @VisibleForTesting
    internal var enqueueWorker: (Context) -> Unit = { TextSidecarRefresh.enqueue(it, ExistingWorkPolicy.APPEND_OR_REPLACE) }

    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    /** How many milliseconds after the wanted one a writer tries before it gives up (see [write]). */
    internal const val FREE_SLOT_TRIES = 1_000L

    /** What one [write] did, for the deleter's always-on line after its commit (never logged inside the transaction). */
    internal enum class Written { MOVED, NOTHING_STORED }

    fun kindOf(page: LibraryRowActions.Page): TrashKind = when (page) {
        LibraryRowActions.Page.Transcripts -> TrashKind.TRANSCRIPT
        LibraryRowActions.Page.Summaries -> TrashKind.SUMMARY
    }

    /**
     * Inside LibraryTextDeleter's transaction, BEFORE the rows are deleted: the payload of [displayName]'s [page] text (Transcripts:
     * the transcript row and its segments; Summaries: the summary row) into `trash_text`, and its entry (state IN_TRASH,
     * hidesName = false, keepDays = [keepDays]). Throws to roll the whole delete back.
     */
    suspend fun writeInTransaction(
        db: TranscriptDatabase,
        displayName: String,
        page: LibraryRowActions.Page,
        now: Long,
        keepDays: Int,
    ) {
        write(db, displayName, page, now, keepDays, hadAudio = null)
    }

    /**
     * [writeInTransaction], saying what it did. Nothing stored (no transcript row / no summary row): no entry, the delete goes on
     * as before. An older entry of the same name and kind is never touched: the new one takes the next free millisecond at or
     * after [now] (so an empty or a restore running on the older one acts on the older one only).
     */
    internal suspend fun write(
        db: TranscriptDatabase,
        displayName: String,
        page: LibraryRowActions.Page,
        now: Long,
        keepDays: Int,
        hadAudio: Boolean?,
    ): Written {
        require(keepDays > TrashSettings.KEEP_OFF) { "a stored entry never holds keepDays 0" }
        val kind = kindOf(page)
        val trash = db.trashDao()
        val text = readText(db, displayName, page) ?: return Written.NOTHING_STORED
        // The next free millisecond, bounded: a name with that many entries in one second is not real; the delete fails, nothing lost.
        val at = (now until now + FREE_SLOT_TRIES).firstOrNull { trash.find(displayName, kind, it) == null && trash.text(displayName, kind, it) == null }
            ?: throw IllegalStateException("no free trash key")
        trash.putText(TrashTextEntry(displayName, kind, TextTrashPayload.encode(text, hadAudio), at))
        trash.put(entryFor(displayName, kind, at, keepDays))
        return Written.MOVED
    }

    private suspend fun readText(db: TranscriptDatabase, name: String, page: LibraryRowActions.Page): TextTrashPayload.Text? =
        when (page) {
            LibraryRowActions.Page.Transcripts -> db.transcriptDao().findTranscript(name)?.let { row ->
                TextTrashPayload.Text.Transcript(row, db.transcriptDao().segmentsFor(name))
            }
            LibraryRowActions.Page.Summaries -> db.summaryDao().summary(name)?.let { TextTrashPayload.Text.Summary(it) }
        }

    private fun entryFor(name: String, kind: TrashKind, now: Long, keepDays: Int) = TrashEntry(
        displayName = name, kind = kind, state = TrashState.IN_TRASH, hidesName = false, trashedAt = now, keepDays = keepDays,
        localPlacement = LocalPlacement.NONE, origLocalUri = null, localParentUri = null, trashLocalUri = null,
        localSize = null, localModified = null, driveUri = null, driveSize = null, driveModified = null,
        sidecarUris = "", catalogJson = null, label = null, appKey = null, durationMs = null, bytes = 0L, lastTryAt = 0L,
    )

    private enum class Restore { RESTORED, NEWER_TEXT, NOT_IN_TRASH, BUSY, UNREADABLE, RECORDING_GONE, LIBRARY_UNREAD }

    /**
     * Puts [key]'s text back in one transaction: re-inserts the rows, clears the #475 user-deleted mark (TRANSCRIPT), drops the
     * entry and its payload, and re-dirties the `.md`. [RestoreResult.NewerText] when a newer row exists (F15), nothing changed.
     * Called by part A's [RecordingTrash.restore] for text keys.
     *
     * An IN_TRASH entry restores, and so does one the caller journalled RESTORING first; a refused restore puts RESTORING back to
     * IN_TRASH. EMPTYING, MOVING and UNRECOGNISED are left alone ([RestoreResult.Unknown]). A database failure is Unknown too.
     */
    suspend fun restore(context: Context, key: TrashKey): RestoreResult {
        if (!key.kind.isText || !TranscriptDatabase.exists(context)) return logged(context, key, Restore.NOT_IN_TRASH)
        val outcome = runCatchingSuspend {
            // Read before the transaction (another database); null = unreadable. A delete racing this restore runs the cascade
            // after the catalog drop, which takes a restored text with the rest of the call.
            val inLibrary = RecordingCatalog.contains(context, key.displayName)
            val db = TranscriptDatabase.get(context)
            db.withTransaction { restoreLocked(db, key, clock(), inLibrary) }
        }.getOrElse {
            CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_RESTORE_FAILED, Arg.cls(it)))
            return RestoreResult.Unknown
        }
        if (outcome == Restore.RESTORED) {
            // After the commit; the mark is durable, so a failed enqueue is caught up by the deleter's app-start check.
            runCatchingSuspend { enqueueWorker(context) }.onFailure {
                CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_WORKER_NOT_QUEUED, Arg.cls(it)))
            }
        }
        return logged(context, key, outcome)
    }

    private suspend fun restoreLocked(db: TranscriptDatabase, key: TrashKey, now: Long, inLibrary: Boolean?): Restore {
        val trash = db.trashDao()
        val name = key.displayName
        val entry = trash.find(name, key.kind, key.trashedAt) ?: return Restore.NOT_IN_TRASH
        if (entry.state != TrashState.IN_TRASH && entry.state != TrashState.RESTORING) return Restore.BUSY
        val payload = trash.text(name, key.kind, key.trashedAt)?.payload
        val text = payload?.let { TextTrashPayload.decode(it, name) }
        // Review M2: a text that belonged to a recording comes back only while that recording is in the library (never as an
        // orphan of a call deleted for good, or under a hidden merge part); a transcribe-only import (hadAudio = false) is the item.
        val needsRecording = payload == null || TextTrashPayload.hadAudio(payload) != false
        val refusal = when {
            text == null || !matches(text, key.kind) -> Restore.UNREADABLE
            needsRecording && inLibrary == null -> Restore.LIBRARY_UNREAD
            needsRecording && inLibrary == false -> Restore.RECORDING_GONE
            hasNewer(db, name, key.kind) -> Restore.NEWER_TEXT
            else -> null
        }
        if (refusal != null) {
            if (entry.state == TrashState.RESTORING) trash.setState(name, key.kind, key.trashedAt, TrashState.IN_TRASH, now)
            return refusal
        }
        when (text) {
            is TextTrashPayload.Text.Transcript -> {
                // A row trashed mid-run comes back as needing to run again, never stuck RUNNING (review LOW).
                val row = if (text.row.state == TranscriptState.RUNNING) text.row.copy(state = TranscriptState.QUEUED, errorMessage = null) else text.row
                db.transcriptDao().upsertTranscript(row)
                if (text.segments.isNotEmpty()) db.transcriptDao().insertSegments(text.segments)
                // The user brought the words back: the lasting #475 mark of their delete goes, as a Transcribe tap clears it.
                db.textDeleteDao().clearUserDeleted(name)
            }
            is TextTrashPayload.Text.Summary -> db.summaryDao().upsert(text.row)
            null -> return Restore.UNREADABLE // unreachable: refused above
        }
        db.textDeleteDao().markDirty(name, now)
        trash.removeText(name, key.kind, key.trashedAt)
        trash.remove(name, key.kind, key.trashedAt)
        return Restore.RESTORED
    }

    private fun matches(text: TextTrashPayload.Text, kind: TrashKind): Boolean = when (text) {
        is TextTrashPayload.Text.Transcript -> kind == TrashKind.TRANSCRIPT
        is TextTrashPayload.Text.Summary -> kind == TrashKind.SUMMARY
    }

    /** F15: any row of the kind (a queued or failed transcript too, and orphan segments) is newer than the trashed one. */
    private suspend fun hasNewer(db: TranscriptDatabase, name: String, kind: TrashKind): Boolean = when (kind) {
        TrashKind.TRANSCRIPT -> db.transcriptDao().findTranscript(name) != null || db.transcriptDao().segmentsFor(name).isNotEmpty()
        TrashKind.SUMMARY -> db.summaryDao().summary(name) != null
        TrashKind.RECORDING -> true
    }

    private fun logged(context: Context, key: TrashKey, outcome: Restore): RestoreResult {
        return when (outcome) {
            Restore.RESTORED -> RestoreResult.Restored().also { CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_RESTORED, Arg.code(key.kind))) }
            Restore.NEWER_TEXT -> RestoreResult.NewerText.also { CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_RESTORE_NEWER_TEXT, Arg.code(key.kind))) }
            Restore.NOT_IN_TRASH -> RestoreResult.NotInTrash.also { CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_RESTORE_NOT_IN_TRASH, Arg.code(key.kind))) }
            Restore.BUSY -> RestoreResult.Unknown.also { CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_RESTORE_BUSY, Arg.code(key.kind))) }
            Restore.UNREADABLE -> RestoreResult.Unknown.also { CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_RESTORE_PAYLOAD_UNREADABLE, Arg.code(key.kind))) }
            Restore.RECORDING_GONE -> RestoreResult.NotInTrash.also { CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_RESTORE_RECORDING_GONE, Arg.code(key.kind))) }
            Restore.LIBRARY_UNREAD -> RestoreResult.Unknown.also { CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_RESTORE_LIBRARY_UNREAD, Arg.code(key.kind))) }
        }
    }

    /**
     * Deletes [key]'s payload and entry for good, in one transaction. Called by part A's empty for text keys. True when an entry was
     * removed; false when there was none (or [key] is not a text key). Throws on a database failure: the caller keeps the entry.
     */
    suspend fun deleteForever(context: Context, key: TrashKey): Boolean {
        if (!key.kind.isText || !TranscriptDatabase.exists(context)) return false
        val db = TranscriptDatabase.get(context)
        val removed = db.withTransaction {
            db.trashDao().removeText(key.displayName, key.kind, key.trashedAt)
            db.trashDao().remove(key.displayName, key.kind, key.trashedAt) > 0
        }
        if (removed) CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_DELETED_FOREVER, Arg.code(key.kind)))
        return removed
    }

    /**
     * F14, for [com.baba.callvault.data.transcripts.TranscriptCascade]: [displayNames]' trashed text and their TRANSCRIPT and
     * SUMMARY entries go with the recording, in one transaction. A RECORDING entry is part A's and is never touched here. Returns
     * the number of payloads removed; throws on a database failure (the cascade logs it).
     */
    internal suspend fun forgetFor(db: TranscriptDatabase, displayNames: Collection<String>): Int = db.withTransaction {
        val trash = db.trashDao()
        displayNames.sumOf { name ->
            trash.removeTextEntriesFor(name)
            trash.removeAllTextFor(name)
        }
    }
}
