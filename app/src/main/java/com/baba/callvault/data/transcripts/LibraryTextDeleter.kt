/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.data.transcripts

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import androidx.work.ExistingWorkPolicy
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.UserWrites
import com.baba.callvault.data.transcripts.db.TextKind
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.summary.SummaryControl
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.interop.SidecarMarks
import com.baba.callvault.system.interop.TextSidecarRefresh
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.transcription.TranscriptionControl
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The one text delete of the library pages, for one row and for many (G11-A2 §2.3, N2-108, BabApps #441).
 *
 * | step | Transcripts page | Summaries page |
 * |---|---|---|
 * | 0. before the FIFO item (L10) | the recording's transcription cancel AND its summary cancel | its summary cancel ONLY (R2-H1) |
 * | 1. one transaction per name | transcript rows; stamps (name, TRANSCRIPT) and (name, SUMMARY); the lasting user-deleted mark (#475); the dirty mark | summary row; stamp (name, SUMMARY); the dirty mark |
 * | 2. after the commit | the Transcribe-again backup cleared; the sidecar worker queued | the worker queued; the backup and the transcript never touched |
 *
 * - The stamps make a run REQUESTED before the delete store nothing however late it claims (G10 §2.7). The Transcripts page
 *   stamps SUMMARY too, so a summary requested from the deleted words stores nothing ONCE G10-D's SummaryRunner checks it;
 *   until then only the per-name summary cancel (step 0) protects (review r1 L2). A stored summary is NOT deleted (L6).
 * - A Transcripts delete also sets the lasting user-deleted mark (#475): no automatic run transcribes it again.
 * - The dirty mark is written for every text delete whatever the sidecar setting (R2-M4): a `.md` written while it was on must
 *   still lose the text. [TextSidecarRefresh] clears it, with retries and no give-up (Q35).
 * - A transaction that throws changes nothing for that name; the name is reported failed and stays selected.
 * - Each result is queued unseen as a [BatchResult] (L4); the page shows them in order on return and clears the selection then.
 *
 * Step 0 runs off the caller and off the FIFO (a cancel never delays a note save, L10); step 1 is one FIFO item of
 * [UserWrites], so writes to one recording never land out of order; nothing here suspends the caller.
 */
object LibraryTextDeleter {

    /** What one delete did. [seq] tells results apart; a result leaves [results] once the page has shown it (L4). */
    data class BatchResult(
        val seq: Long,
        val page: LibraryRowActions.Page,
        val deleted: List<String>,
        val failed: List<String>,
        /** How many `.md` files beside recordings are still to be brought in line (the worker clears them). */
        val sidecarsPending: Int,
    )

    /** How long a stamp is kept (the prune at app start, by `createdAt` only). */
    private val STAMP_KEEP_MS = TimeUnit.DAYS.toMillis(7)

    private val seqs = AtomicLong(0)
    private val _results = MutableStateFlow<List<BatchResult>>(emptyList())

    /**
     * Every result not yet shown, oldest first (review r1 LOW: two deletes finishing while the page is away both reach it, never
     * only the last). The page shows the first and calls [markSeen], which removes it.
     */
    val results: StateFlow<List<BatchResult>> = _results.asStateFlow()

    /** The page showed result [seq]: it leaves the queue and is not shown again (a rotation, a return to the page). */
    fun markSeen(seq: Long) = _results.update { queued -> queued.filterNot { it.seq == seq } }

    private fun publish(result: BatchResult) = _results.update { it + result }

    @VisibleForTesting
    internal fun resetForTest() {
        _results.value = emptyList()
        seqs.set(0)
        inFlight.clear()
    }

    /** The non-blocking per-recording cancels of step 0. Seams for tests; G10's per-name APIs in the app. */
    internal class Cancels(
        val transcription: (Context, Collection<String>) -> Unit,
        val summary: (Context, Collection<String>) -> Unit,
    )

    @VisibleForTesting
    internal var cancels = Cancels(
        // Scope TRANSCRIPT reaches this recording's transcription and summary runs, never another recording's (G10 §2.7).
        transcription = { context, names -> TranscriptionControl.cancelFor(context, names, TranscriptionControl.Scope.TRANSCRIPT) },
        // Per name; never SummaryScheduler.stopNow, which stops every summary (brief correction 1).
        summary = { context, names -> SummaryControl.cancelFor(context, names) },
    )

    /** Queues the sidecar worker. A seam for tests; WorkManager in the app. */
    @VisibleForTesting
    internal var enqueueWorker: (Context, ExistingWorkPolicy) -> Unit = { context, policy -> TextSidecarRefresh.enqueue(context, policy) }

    /** Runs inside each name's transaction after its writes. A seam that lets a test make the transaction throw. */
    @VisibleForTesting
    internal var insideTransactionForTest: (suspend (String) -> Unit)? = null

    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    /**
     * Deletes the [page]'s text of [names]. Returns at once with the result's sequence number; the result is published on
     * [results] when step 1 has committed. Never suspends and never blocks the caller (the main thread).
     */
    fun delete(context: Context, names: Collection<String>, page: LibraryRowActions.Page): Long {
        val app = context.applicationContext
        val picked = names.distinct()
        if (picked.isEmpty()) return 0L
        val seq = seqs.incrementAndGet()
        val done = CompletableDeferred<Unit>()
        inFlight[seq] = done // before this returns, so a tap made after it waits for it
        val finish = { inFlight.remove(seq); done.complete(Unit) }
        UserWrites.launchDurable(UserWrites.Kind.TEXT_DELETE) {
            try {
                issueCancels(app, picked, page)
                // The FIFO item is enqueued only after the cancels were issued (L10).
                UserWrites.write(app, UserWrites.Kind.TEXT_DELETE, null) {
                    try { publish(deleteNow(app, picked, page, seq)) } finally { finish() }
                }
            } catch (e: Throwable) {
                finish()
                throw e
            }
        }
        return seq
    }

    /** Deletes tapped and not yet committed. A user's Transcribe waits for them ([awaitInFlight]). */
    private val inFlight = java.util.concurrent.ConcurrentHashMap<Long, CompletableDeferred<Unit>>()

    private const val IN_FLIGHT_WAIT_MS = 10_000L

    /**
     * Waits (bounded) until every text delete tapped before now has committed, so a Transcribe tapped after a delete reads a
     * sequence at or above its stamp and clears a mark set before it (review r1 LOW). On a timeout the request goes on and the
     * line says so; the worst case is the old "tap again" message, never deleted text coming back.
     */
    suspend fun awaitInFlight(context: Context) {
        val pending = inFlight.values.toList()
        if (pending.isEmpty()) return
        val settled = withTimeoutOrNull(IN_FLIGHT_WAIT_MS) { pending.forEach { it.await() } } != null
        if (!settled) CallEndLog.record(context, "transcription request: an earlier text delete has not finished; requested anyway")
    }

    /** Step 0. Each cancel on its own: one that throws never skips the other, and never stops the delete. */
    private fun issueCancels(context: Context, names: List<String>, page: LibraryRowActions.Page) {
        if (page == LibraryRowActions.Page.Transcripts) {
            runCatching { cancels.transcription(context, names) }.onFailure { logCancelFailure(context, "transcription", it) }
        }
        runCatching { cancels.summary(context, names) }.onFailure { logCancelFailure(context, "summary", it) }
    }

    @LegacyAlwaysOnLine
    private fun logCancelFailure(context: Context, what: String, e: Throwable) {
        val failureClass = e.javaClass.simpleName
        CallEndLog.record(context, "text delete: $what cancel failed ($failureClass); the stamp still blocks a late store")
    }

    /** Steps 1 and 2, in the FIFO consumer. Internal for tests, which call it directly. */
    internal suspend fun deleteNow(context: Context, names: List<String>, page: LibraryRowActions.Page, seq: Long): BatchResult {
        // A delete can only happen where rows exist; with no database there is no text, no file holding it, and nothing to mark.
        if (!TranscriptDatabase.exists(context)) return BatchResult(seq, page, deleted = names, failed = emptyList(), sidecarsPending = 0)
        // Only the open can fail before any commit: then, and only then, nothing was deleted (review r1 LOW).
        val db = runCatchingSuspend { TranscriptDatabase.get(context) }.getOrElse {
            val failureClass = it.javaClass.simpleName
            CallEndLog.record(context, "text delete: nothing deleted; the database could not be opened ($failureClass)")
            return BatchResult(seq, page, deleted = emptyList(), failed = names, sidecarsPending = 0)
        }
        val deleted = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (name in names) {
            val committed = runCatchingSuspend { db.withTransaction { deleteOne(db, name, page, clock()) } }
            if (committed.isSuccess) {
                deleted += name
            } else {
                failed += name
                val failureClass = committed.exceptionOrNull()!!.javaClass.simpleName
                CallEndLog.record(context, "text delete: one text not deleted; nothing changed for it ($failureClass)")
            }
        }
        // Step 2, after the commits. The backup clear only on the Transcripts page (R2-H1); a death before it is covered by the
        // TRANSCRIPT stamp, which stops G10 restoring the backup (L11).
        // Each after-commit step on its own: a throw there never turns committed deletes into "nothing deleted".
        if (page == LibraryRowActions.Page.Transcripts) {
            runCatchingSuspend { deleted.forEach { TranscribeAgainBackup.clear(context, it) } }.onFailure {
                val failureClass = it.javaClass.simpleName
                CallEndLog.record(context, "text delete: deleted, but the transcribe-again backup not cleared ($failureClass); the stamp blocks its restore")
            }
        }
        if (deleted.isNotEmpty()) queueWorker(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        val pageKind = if (page == LibraryRowActions.Page.Transcripts) "transcripts" else "summaries"
        CallEndLog.record(context, "text delete: ${deleted.size} deleted, ${failed.size} not deleted ($pageKind)")
        val pending = runCatchingSuspend { deleted.count { mayHaveSidecar(context, it) } }.getOrDefault(deleted.size) // unknown: say "updating"
        return BatchResult(seq, page, deleted.toList(), failed.toList(), sidecarsPending = pending)
    }

    /**
     * Whether a `.md` beside [name]'s audio may hold the deleted text, for the result's words only (the mark is written for every
     * delete, R2-M4): with the setting on, yes; with it off, unless SidecarMarks positively knows no file exists (NONE).
     */
    private fun mayHaveSidecar(context: Context, name: String): Boolean {
        if (AppPreferences(context).isWriteTranscriptSidecarEnabled()) return true
        return SidecarMarks.markOf(context, TranscriptSidecar.sidecarNameFor(name)) != SidecarMarks.Mark.NONE
    }

    private suspend fun deleteOne(db: TranscriptDatabase, name: String, page: LibraryRowActions.Page, now: Long) {
        val marks = db.textDeleteDao()
        when (page) {
            LibraryRowActions.Page.Transcripts -> {
                db.transcriptDao().deleteFor(name)
                marks.stamp(name, TextKind.TRANSCRIPT, now)
                marks.stamp(name, TextKind.SUMMARY, now)
                // Lasting (#475): no automatic run (the nightly sweep, after-call) transcribes it again; only the user's tap does.
                marks.markUserDeleted(name, now)
            }
            LibraryRowActions.Page.Summaries -> {
                db.summaryDao().deleteFor(name)
                marks.stamp(name, TextKind.SUMMARY, now)
            }
        }
        marks.markDirty(name, now)
        insideTransactionForTest?.invoke(name)
    }

    /**
     * App start (CallVaultApplication, off main), only when transcripts.db exists (L1): a clean-up owed from an earlier process
     * (a death between the commit and the enqueue, a worker cancelled) is queued again, and stamps older than 7 days pruned.
     * An unreadable count queues the worker anyway: it reads the table itself and ends at once when nothing is owed.
     */
    suspend fun atAppStart(context: Context) {
        if (!TranscriptDatabase.exists(context)) return
        val dao = TranscriptDatabase.get(context).textDeleteDao()
        runCatchingSuspend { dao.pruneOlderThan(clock() - STAMP_KEEP_MS) }.onFailure {
            val failureClass = it.javaClass.simpleName
            CallEndLog.record(context, "text delete: old stamps not pruned ($failureClass); tried again next start")
        }
        val owed = runCatchingSuspend { dao.dirtyCount() }
        when {
            owed.isFailure -> {
                val failureClass = owed.exceptionOrNull()!!.javaClass.simpleName
                CallEndLog.record(context, "text sidecar refresh: pending count unread at start ($failureClass); worker queued")
                queueWorker(context, ExistingWorkPolicy.KEEP)
            }
            owed.getOrThrow() > 0 -> {
                CallEndLog.record(context, "text sidecar refresh: ${owed.getOrThrow()} pending at start; worker queued")
                queueWorker(context, ExistingWorkPolicy.KEEP)
            }
        }
    }

    private fun queueWorker(context: Context, policy: ExistingWorkPolicy) {
        runCatching { enqueueWorker(context, policy) }.onFailure {
            val failureClass = it.javaClass.simpleName
            // The marks are durable: the next app start queues the worker again.
            CallEndLog.record(context, "text sidecar refresh: worker not queued ($failureClass); the next app start queues it")
        }
    }
}
