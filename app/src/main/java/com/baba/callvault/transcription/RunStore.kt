/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.room.withTransaction
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.TranscribeAgainBackup
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.data.transcripts.db.VerifyPendingEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.delay

/**
 * Store, then verify, then settle later (G10 §2.2 steps 3-6, #190, H7, M9): a deleted call's transcript is never
 * re-created, and a finished transcript is never discarded on an unknown.
 */
object RunStore {

    private const val TAG = "CV:RunStore"

    const val VERIFY_READS = 3
    const val VERIFY_GAP_MS = 200L

    sealed interface StoreResult
    /** Stored, with its `verify_pending` mark. */
    data class Stored(val updatedAt: Long) : StoreResult
    /** A delete stamp newer than the request: nothing stored, no backup restored. */
    data object StampBlocked : StoreResult
    /** A terminal interrupt landed before the commit: nothing stored; the runner takes its §2.5 row. */
    data object Interrupted : StoreResult

    /**
     * KEEP: present. KEEP_PENDING: unknown, kept with its mark. UNDO: positive evidence the text must go (the run's own
     * Delete interrupt). PARK: positive evidence the file vanished outside the app (a ForgottenRecordings record): the
     * rows move into that record's key, so a later file with the same name never inherits them.
     */
    enum class Verdict { KEEP, KEEP_PENDING, UNDO, PARK }

    /** What a verify left behind, for the runner's next steps (a transcribe-only import keeps its audio unless KEPT). */
    enum class Outcome { KEPT, PENDING, UNDONE }

    /**
     * The store transaction (step 3.1): the stamp check, then the segments, the DONE row and the `verify_pending` mark
     * together. A throw (an unreadable database, or [DeleteStamps.Unread]) stores nothing and propagates: the runner
     * keeps the row QUEUED, resumable, and stores nothing on a guess.
     */
    suspend fun store(
        context: Context,
        token: RunToken,
        segments: List<TranscriptSegmentEntry>,
        row: (updatedAt: Long) -> TranscriptEntry,
    ): StoreResult {
        val db = TranscriptDatabase.get(context)
        return db.withTransaction {
            when (val stamp = DeleteStamps.newestId(context, token.name, DeleteStamps.Kind.TRANSCRIPT)) {
                is DeleteStamps.Read -> if (stamp.id > token.requestSeq) return@withTransaction StampBlocked
                DeleteStamps.Unread -> error("could not read the delete stamps")
                DeleteStamps.None -> Unit
            }
            // Re-checked inside the transaction: a Stop or a delete that landed after the decode must not overwrite the
            // previous words, which a "transcribe again" keeps in the database until this very commit.
            if (token.isTerminal) return@withTransaction Interrupted
            val updatedAt = System.currentTimeMillis()
            db.transcriptDao().replaceSegments(token.name, segments)
            db.transcriptDao().upsertTranscript(row(updatedAt))
            db.verifyPendingDao().insert(VerifyPendingEntry(token.name, token.runId, updatedAt, token.requestSeq))
            Stored(updatedAt)
        }
    }

    /**
     * The verify table (step 3.2), positive evidence only (r2 H1g): "no catalog row" is NOT evidence of deletion (a
     * re-seed, a merge's hidden part, an import), so it keeps the transcript and its mark. Reads the catalog up to
     * [VERIFY_READS] times, [VERIFY_GAP_MS] apart, and stops at the first decisive read.
     */
    suspend fun verdict(
        token: RunToken,
        hiddenPart: suspend () -> Boolean = { false },
        forgotten: suspend () -> Boolean = { false },
        contains: suspend () -> Boolean?,
    ): Verdict {
        if (token.interrupt is Interrupt.Delete) return Verdict.UNDO
        if (presence(contains, hiddenPart) == true) return Verdict.KEEP
        if (token.interrupt is Interrupt.Delete) return Verdict.UNDO
        if (forgotten()) return Verdict.PARK
        return Verdict.KEEP_PENDING
    }

    /** True when the catalog holds the name or it is a hidden merge part (both PRESENT); null when never decided. */
    private suspend fun presence(contains: suspend () -> Boolean?, hiddenPart: suspend () -> Boolean): Boolean? {
        repeat(VERIFY_READS) { attempt ->
            if (contains() == true) return true
            if (hiddenPart()) return true
            if (attempt < VERIFY_READS - 1) delay(VERIFY_GAP_MS)
        }
        return null
    }

    private suspend fun isHiddenPart(context: Context, name: String): Boolean =
        name in com.baba.callvault.data.merge.HiddenMergeParts.now(context)

    /** The key of the newest ForgottenRecordings record for [name], or null: positive evidence the file vanished. */
    fun forgottenKeyFor(context: Context, name: String, sinceMs: Long): String? =
        com.baba.callvault.data.recordings.ForgottenRecordings.all(context)
            .filter { it.name == name && it.forgottenAt >= sinceMs }.maxByOrNull { it.forgottenAt }?.key

    /** Runs the verify after a [Stored] and acts on it. */
    suspend fun verify(context: Context, token: RunToken, stored: Stored): Outcome {
        val safe = Arg.recording(token.name)
        val verdict = verdict(
            token,
            contains = { RecordingCatalog.contains(context, token.name) },
            hiddenPart = { isHiddenPart(context, token.name) },
            forgotten = { forgottenKeyFor(context, token.name, token.requestedAtMs) != null },
        )
        return when (verdict) {
            Verdict.KEEP -> {
                clearMark(context, token.name, token.runId)
                if (token.interrupt == Interrupt.UserStop) {
                    CallEndLog.record(context, SafeLine.of(LibraryLines.VERIFY_STOP_AFTER_STORE, safe))
                }
                Outcome.KEPT
            }
            Verdict.KEEP_PENDING -> {
                CallEndLog.record(context, SafeLine.of(LibraryLines.VERIFY_PENDING_UNCONFIRMED, safe))
                Outcome.PENDING
            }
            Verdict.UNDO -> {
                undo(context, token.name, token.runId, stored.updatedAt)
                CallEndLog.record(context, SafeLine.of(deletedWhat(token.interrupt), safe))
                Outcome.UNDONE
            }
            Verdict.PARK -> {
                val key = forgottenKeyFor(context, token.name, token.requestedAtMs)
                if (key != null && park(context, token.name, token.runId, stored.updatedAt, key)) Outcome.UNDONE else Outcome.PENDING
            }
        }
    }

    private fun deletedWhat(stop: Interrupt?): LibraryLines =
        if (stop is Interrupt.Delete && stop.scope == Interrupt.Delete.Scope.TEXT) LibraryLines.VERIFY_DISCARDED_TEXT else LibraryLines.VERIFY_DISCARDED_RECORDING

    /** Moves the run's rows into the forgotten record's key; false (kept, pending) when the move did not happen. */
    private suspend fun park(context: Context, name: String, runId: Long, updatedAt: Long, key: String): Boolean {
        val db = TranscriptDatabase.get(context)
        // The "still this run's row" check and the move are ONE transaction (a row replaced in between is never carried away).
        val moved = runCatchingSuspend {
            db.withTransaction {
                if (db.transcriptDao().findTranscript(name)?.updatedAt != updatedAt) null
                else com.baba.callvault.data.transcripts.TranscriptRekey.rename(context, name, key)
            }
        }.getOrDefault(false)
        if (moved == null) {
            clearMark(context, name, runId)
            return true
        }
        val safe = Arg.recording(name)
        if (!moved) {
            CallEndLog.record(context, SafeLine.of(LibraryLines.VERIFY_PENDING_NOT_SET_ASIDE, safe))
            return false
        }
        clearMark(context, name, runId)
        CallEndLog.record(context, SafeLine.of(LibraryLines.VERIFY_SET_ASIDE, safe))
        return true
    }

    /**
     * Undoes ONE run's rows: only while the stored row is still that run's (`updatedAt` matches), in one transaction with
     * clearing its mark. Never restores a backup (the delete cleared it, or no catalog row owns the name). The sidecar
     * written for the discarded text is cleared through the existing writer, device and Drive (step 6).
     */
    suspend fun undo(context: Context, name: String, runId: Long, updatedAt: Long) {
        val db = TranscriptDatabase.get(context)
        db.withTransaction {
            if (db.transcriptDao().findTranscript(name)?.updatedAt == updatedAt) db.transcriptDao().deleteFor(name)
            db.verifyPendingDao().clear(name, runId)
        }
        TranscribeAgainBackup.clear(context, name)
        runCatchingSuspend { TranscriptSidecar.applyFor(context, name) }
            .onFailure { AppLogger.w(TAG, "Could not clear the sidecar of a discarded transcript: ${it.javaClass.simpleName}") }
    }

    private suspend fun clearMark(context: Context, name: String, runId: Long) {
        runCatchingSuspend { TranscriptDatabase.get(context).verifyPendingDao().clear(name, runId) }
            .onFailure { AppLogger.w(TAG, "Could not clear a verify mark: ${it.javaClass.simpleName}") }
    }

    /**
     * Settles every pending verify (step 4), at app start and whenever the cascade runs (the "retry with backoff": no new
     * job). Positive evidence only (r2 H1g): present (catalog or hidden merge part) clears, and a transcribe-only import's
     * audio goes now that its transcript is confirmed; a transcript delete stamp newer than the run's request undoes that
     * run; a ForgottenRecordings record parks the rows with it; anything else (no row, unreadable) keeps.
     */
    suspend fun settlePending(
        context: Context,
        contains: suspend (String) -> Boolean? = { RecordingCatalog.contains(context, it) },
        hiddenPart: suspend (String) -> Boolean = { isHiddenPart(context, it) },
        // Settle knows the store time, not the request time: only a record forgotten after the store counts (a record
        // between the request and the store was already seen by the run's own verify).
        forgottenKey: (String, Long) -> String? = { name, storedAt -> forgottenKeyFor(context, name, storedAt) },
        afterConfirmed: suspend (String) -> Unit = { com.baba.callvault.data.recordings.TranscribeOnlyAudio.deleteAfterTranscript(context, it) },
    ): Int {
        if (!TranscriptDatabase.exists(context)) return 0
        val marks = runCatchingSuspend { TranscriptDatabase.get(context).verifyPendingDao().all() }.getOrElse {
            AppLogger.w(TAG, "verify marks unreadable: ${it.javaClass.simpleName}")
            CallEndLog.record(context, SafeLine.of(LibraryLines.VERIFY_SETTLE_MARKS_UNREADABLE))
            return 0
        }
        var settled = 0
        for (mark in marks) {
            val name = mark.displayName
            val safe = Arg.recording(name)
            val stamp = DeleteStamps.newestId(context, name, DeleteStamps.Kind.TRANSCRIPT)
            when {
                stamp is DeleteStamps.Read && stamp.id > mark.requestSeq -> {
                    undo(context, name, mark.runId, mark.updatedAt)
                    CallEndLog.record(context, SafeLine.of(LibraryLines.VERIFY_SETTLE_DISCARDED, safe))
                    settled++
                }
                stamp !is DeleteStamps.Unread && (contains(name) == true || hiddenPart(name)) -> {
                    clearMark(context, name, mark.runId)
                    runCatchingSuspend { afterConfirmed(name) }
                        .onFailure { AppLogger.w(TAG, "after-confirm step failed: ${it.javaClass.simpleName}") }
                    settled++
                }
                else -> {
                    // Read once: a second read could differ (a record forgotten in between) and unwrap a null.
                    val key = if (stamp !is DeleteStamps.Unread) forgottenKey(name, mark.updatedAt) else null
                    if (key != null) {
                        if (park(context, name, mark.runId, mark.updatedAt, key)) settled++
                    } else {
                        CallEndLog.record(context, SafeLine.of(LibraryLines.VERIFY_SETTLE_STILL_PENDING, safe))
                    }
                }
            }
        }
        return settled
    }
}
