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

    enum class Verdict { KEEP, KEEP_PENDING, UNDO }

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

    /** The verify table (step 3.2). Reads the catalog up to [VERIFY_READS] times, [VERIFY_GAP_MS] apart, while UNREAD. */
    suspend fun verdict(token: RunToken, contains: suspend () -> Boolean?): Verdict {
        if (token.interrupt is Interrupt.Delete) return Verdict.UNDO
        var present: Boolean? = null
        repeat(VERIFY_READS) { attempt ->
            present = contains()
            if (present != null) return@repeat
            if (attempt < VERIFY_READS - 1) delay(VERIFY_GAP_MS)
        }
        if (token.interrupt is Interrupt.Delete) return Verdict.UNDO
        return when (present) {
            false -> Verdict.UNDO // the row is gone without a cascade: no data under a name no row owns (M9)
            null -> Verdict.KEEP_PENDING
            // Present. A Stop, a system stop or a yield after the commit has nothing left to stop: the decode is done.
            true -> Verdict.KEEP
        }
    }

    /** Runs the verify after a [Stored] and acts on it. Returns whether the stored transcript stays. */
    suspend fun verify(context: Context, token: RunToken, stored: Stored): Boolean {
        val safe = CallEndLog.safeName(token.name)
        return when (verdict(token) { RecordingCatalog.contains(context, token.name) }) {
            Verdict.KEEP -> {
                clearMark(context, token.name, token.runId)
                if (token.interrupt == Interrupt.UserStop) {
                    CallEndLog.record(context, "transcription stop came after the store; result kept ($safe)")
                }
                true
            }
            Verdict.KEEP_PENDING -> {
                CallEndLog.record(context, "transcription verify pending: catalog unread ($safe)")
                true
            }
            Verdict.UNDO -> {
                undo(context, token.name, token.runId, stored.updatedAt)
                CallEndLog.record(context, "transcription: result discarded, recording gone ($safe, ${token.interrupt?.code ?: "missing"})")
                false
            }
        }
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
        runCatchingSuspend { TranscriptSidecar.writeOrClear(context, name) }
            .onFailure { AppLogger.w(TAG, "Could not clear the sidecar of a discarded transcript: ${it.javaClass.simpleName}") }
    }

    private suspend fun clearMark(context: Context, name: String, runId: Long) {
        runCatchingSuspend { TranscriptDatabase.get(context).verifyPendingDao().clear(name, runId) }
            .onFailure { AppLogger.w(TAG, "Could not clear a verify mark: ${it.javaClass.simpleName}") }
    }

    /**
     * Settles every pending verify (step 4): at app start and whenever the cascade runs. READ true clears; READ false, or
     * a transcript delete stamp newer than that run's request, undoes ONLY that run's rows; UNREAD keeps for next time.
     * Returns how many marks were settled.
     */
    suspend fun settlePending(context: Context, contains: suspend (String) -> Boolean? = { RecordingCatalog.contains(context, it) }): Int {
        if (!TranscriptDatabase.exists(context)) return 0
        val marks = runCatchingSuspend { TranscriptDatabase.get(context).verifyPendingDao().all() }.getOrElse {
            AppLogger.w(TAG, "verify marks unreadable: ${it.javaClass.simpleName}")
            CallEndLog.record(context, "transcription verify settle: marks unreadable; kept for the next start")
            return 0
        }
        var settled = 0
        for (mark in marks) {
            val safe = CallEndLog.safeName(mark.displayName)
            val stamp = DeleteStamps.newestId(context, mark.displayName, DeleteStamps.Kind.TRANSCRIPT)
            val present = contains(mark.displayName)
            when {
                present == false || (stamp is DeleteStamps.Read && stamp.id > mark.requestSeq) -> {
                    undo(context, mark.displayName, mark.runId, mark.updatedAt)
                    CallEndLog.record(context, "transcription: result discarded at settle ($safe)")
                    settled++
                }
                present == true && stamp !is DeleteStamps.Unread -> { clearMark(context, mark.displayName, mark.runId); settled++ }
                else -> CallEndLog.record(context, "transcription verify pending: still unread ($safe)")
            }
        }
        return settled
    }
}
