/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import androidx.work.ExistingWorkPolicy
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.UserWrites
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.PreferencesTrashSettings
import com.baba.callvault.data.trash.TextTrash
import com.baba.callvault.data.trash.TrashSettings
import com.baba.callvault.data.transcripts.db.TextKind
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.summary.SummaryControl
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.interop.SidecarMarks
import com.baba.callvault.system.interop.TextSidecarRefresh
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.transcription.TranscriptionControl
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.safelog.templates.TextTrashLines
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

    /** The trash settings (#539). A seam for tests; part C's prefs in the app. */
    @VisibleForTesting
    internal var trashSettings: (Context) -> TrashSettings = { PreferencesTrashSettings(it) }

    /**
     * Deletes the [page]'s text of [names]. Returns at once with the result's sequence number; the result is published on
     * [results] when step 1 has committed. Never suspends and never blocks the caller (the main thread).
     *
     * [choice] (#539, part D): TRASH writes the text into the trash in the same transaction before the rows go; PERMANENT is the
     * delete as before #539. The caller (part C's dialog) resolves it with TrashDeleteRouter.choiceFor first.
     */
    fun delete(
        context: Context,
        names: Collection<String>,
        page: LibraryRowActions.Page,
        choice: DeleteChoice = DeleteChoice.PERMANENT,
    ): Long {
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
                    try { publish(deleteNow(app, picked, page, seq, choice)) } finally { finish() }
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
        if (!settled) CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_REQUEST_EARLIER_DELETE_UNFINISHED))
    }

    /** Step 0. Each cancel on its own: one that throws never skips the other, and never stops the delete. */
    private fun issueCancels(context: Context, names: List<String>, page: LibraryRowActions.Page) {
        if (page == LibraryRowActions.Page.Transcripts) {
            runCatching { cancels.transcription(context, names) }.onFailure { logCancelFailure(context, LibraryLines.TEXT_DELETE_CANCEL_FAILED_TRANSCRIPTION, it) }
        }
        runCatching { cancels.summary(context, names) }.onFailure { logCancelFailure(context, LibraryLines.TEXT_DELETE_CANCEL_FAILED_SUMMARY, it) }
    }

    private fun logCancelFailure(context: Context, template: LibraryLines, e: Throwable) {
        CallEndLog.record(context, SafeLine.of(template, Arg.cls(e)))
    }

    /** Steps 1 and 2, in the FIFO consumer. Internal for tests, which call it directly. */
    internal suspend fun deleteNow(
        context: Context,
        names: List<String>,
        page: LibraryRowActions.Page,
        seq: Long,
        choice: DeleteChoice = DeleteChoice.PERMANENT,
    ): BatchResult {
        // A delete can only happen where rows exist; with no database there is no text, no file holding it, and nothing to mark.
        if (!TranscriptDatabase.exists(context)) return BatchResult(seq, page, deleted = names, failed = emptyList(), sidecarsPending = 0)
        // Only the open can fail before any commit: then, and only then, nothing was deleted (review r1 LOW).
        val db = runCatchingSuspend { TranscriptDatabase.get(context) }.getOrElse {
            CallEndLog.record(context, SafeLine.of(LibraryLines.TEXT_DELETE_NOTHING_DB_UNOPENED, Arg.cls(it)))
            return BatchResult(seq, page, deleted = emptyList(), failed = names, sidecarsPending = 0)
        }
        // #539: the keep days are read BEFORE any transaction (a prefs read never runs inside one).
        val keepDays = if (choice == DeleteChoice.TRASH) trashKeepDays(context) else TrashSettings.KEEP_OFF
        val effective = if (keepDays == TrashSettings.KEEP_OFF) DeleteChoice.PERMANENT else choice
        val deleted = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val trashed = mutableListOf<TextTrash.Written>()
        for (name in names) {
            // Whether the recording is in the library, read before the transaction (another database; null = unreadable): a
            // restore later needs it back unless this is a transcribe-only import (review M2).
            val hadAudio = if (effective == DeleteChoice.TRASH) RecordingCatalog.contains(context, name) else null
            val committed = runCatchingSuspend { db.withTransaction { deleteOne(db, name, page, clock(), effective, keepDays, hadAudio) } }
            if (committed.isSuccess) {
                deleted += name
                committed.getOrNull()?.let { trashed += it }
            } else {
                failed += name
                CallEndLog.record(context, SafeLine.of(LibraryLines.TEXT_DELETE_ONE_NOT_DELETED, Arg.cls(committed.exceptionOrNull()!!)))
            }
        }
        // Step 2, after the commits. The backup clear only on the Transcripts page (R2-H1); a death before it is covered by the
        // TRANSCRIPT stamp, which stops G10 restoring the backup (L11).
        // Each after-commit step on its own: a throw there never turns committed deletes into "nothing deleted".
        if (page == LibraryRowActions.Page.Transcripts) {
            runCatchingSuspend { deleted.forEach { TranscribeAgainBackup.clear(context, it) } }.onFailure {
                CallEndLog.record(context, SafeLine.of(LibraryLines.TEXT_DELETE_BACKUP_NOT_CLEARED, Arg.cls(it)))
            }
        }
        if (deleted.isNotEmpty()) queueWorker(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        logTrash(context, page, choice, effective, deleted.size, trashed)
        val resultLine = if (page == LibraryRowActions.Page.Transcripts) LibraryLines.TEXT_DELETE_RESULT_TRANSCRIPTS else LibraryLines.TEXT_DELETE_RESULT_SUMMARIES
        CallEndLog.record(context, SafeLine.of(resultLine, Arg.count(deleted.size), Arg.count(failed.size)))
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

    /**
     * The keep setting for a TRASH delete. Unreadable (a prefs failure, an impossible value) reads as the default days: the text is
     * kept, never deleted for good on a guess. [TrashSettings.KEEP_OFF] means the trash was turned off: the delete is permanent.
     */
    private fun trashKeepDays(context: Context): Int {
        val read = runCatching { trashSettings(context).keepDays() }
        val days = read.getOrNull()
        if (days != null && days >= TrashSettings.KEEP_OFF) return days
        val failure = read.exceptionOrNull()
        if (failure != null) CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_SETTING_UNREAD, Arg.cls(failure)))
        else CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_SETTING_IMPOSSIBLE))
        return TrashSettings.DEFAULT_KEEP_DAYS
    }

    /** The always-on lines of the trash part of one batch, after every commit (never from inside a transaction that may roll back). */
    private fun logTrash(
        context: Context,
        page: LibraryRowActions.Page,
        asked: DeleteChoice,
        effective: DeleteChoice,
        deletedCount: Int,
        trashed: List<TextTrash.Written>,
    ) {
        if (asked == DeleteChoice.TRASH && effective == DeleteChoice.PERMANENT && deletedCount > 0) {
            CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_OFF_AT_COMMIT, Arg.count(deletedCount)))
        }
        val moved = trashed.count { it != TextTrash.Written.NOTHING_STORED }
        if (moved > 0) CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_MOVED, Arg.count(moved), Arg.code(TextTrash.kindOf(page))))
    }

    /** One name's transaction. Returns what the trash took (TRASH), or null (PERMANENT). */
    private suspend fun deleteOne(
        db: TranscriptDatabase,
        name: String,
        page: LibraryRowActions.Page,
        now: Long,
        choice: DeleteChoice,
        keepDays: Int,
        hadAudio: Boolean?,
    ): TextTrash.Written? {
        // #539 part D: TRASH writes the payload and its entry first, in THIS transaction (a throw rolls the delete back). Every
        // stamp and mark below is still written: a run must not refill the text while it is in the trash.
        val written = if (choice == DeleteChoice.TRASH) TextTrash.write(db, name, page, now, keepDays, hadAudio) else null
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
        return written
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
            CallEndLog.record(context, SafeLine.of(LibraryLines.TEXT_DELETE_STAMPS_NOT_PRUNED, Arg.cls(it)))
        }
        val owed = runCatchingSuspend { dao.dirtyCount() }
        when {
            owed.isFailure -> {
                CallEndLog.record(context, SafeLine.of(LibraryLines.TEXT_SIDECAR_REFRESH_COUNT_UNREAD, Arg.cls(owed.exceptionOrNull()!!)))
                queueWorker(context, ExistingWorkPolicy.KEEP)
            }
            owed.getOrThrow() > 0 -> {
                CallEndLog.record(context, SafeLine.of(LibraryLines.TEXT_SIDECAR_REFRESH_PENDING, Arg.count(owed.getOrThrow())))
                queueWorker(context, ExistingWorkPolicy.KEEP)
            }
        }
    }

    private fun queueWorker(context: Context, policy: ExistingWorkPolicy) {
        runCatching { enqueueWorker(context, policy) }.onFailure {
            // The marks are durable: the next app start queues the worker again.
            CallEndLog.record(context, SafeLine.of(LibraryLines.TEXT_SIDECAR_REFRESH_NOT_QUEUED, Arg.cls(it)))
        }
    }
}
