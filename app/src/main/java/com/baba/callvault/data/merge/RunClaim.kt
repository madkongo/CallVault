/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Taking and giving back a run's claim (BabApps #582, design D3). The only way to [CallBusy.claim].
 *
 * Inside ONE delete-lock section, waited for at most [CLAIM_LOCK_WAIT_MS]: every refusal is checked, the journal is written with every
 * name the run will touch (step CLAIMED), and only then are the names claimed in [CallBusy] as DRAINING. A run never touches anything
 * without its journal on disk; a journal that cannot be written refuses the claim with STORAGE and changes nothing.
 */
internal object RunClaim {

    const val CLAIM_LOCK_WAIT_MS = 30_000L

    /** What a run asks for. */
    sealed interface Request {
        /** A new merge of [inputs] (the person's order; the first is the primary). [folderNames]: one listing made before the lock, or null. */
        data class Merge(val inputs: List<String>, val folderNames: Set<String>?) : Request

        /** An un-merge of [merged]: a new one, or the person's own run over an un-merge journal that is not live. */
        data class UnMerge(val merged: String) : Request

        /** The resume, "Finish now", "Try again" or Stop over an existing journal. */
        data class Takeover(val kind: RunJournal.Kind, val key: String) : Request
    }

    /** A claim this process holds. [journal] is the journal as it was when the claim was taken. */
    class Held internal constructor(val journal: RunJournal.Journal, internal val claim: CallBusy.Claim, val takeover: Boolean) {
        val kind get() = journal.kind
        val key get() = journal.key
        val names: Set<String> get() = journal.nameSet
    }

    sealed interface Taken {
        data class Ok(val held: Held) : Taken
        data class Refused(val failure: MergeFailure) : Taken

        /** A takeover found no journal: it ended meanwhile. */
        data object Gone : Taken
    }

    /** What the release does with the journal (D3). */
    enum class Release {
        /** The run ended in a known, consistent state: the journal goes. */
        CLEAR,

        /** The journal goes only if nothing was touched (step below PUBLISHING); otherwise it stays for the resume. */
        UNTOUCHED,

        /** The journal stays: the resume finishes or rolls back. */
        KEEP,
    }

    suspend fun take(context: Context, request: Request): Taken {
        val taken = withTimeoutOrNull(CLAIM_LOCK_WAIT_MS) { RecordingDeleter.withDeleteLock { takeLocked(context, request) } }
            ?: Taken.Refused(MergeFailure.BUSY_DELETING)
        if (taken is Taken.Refused) log(context, SafeLine.of(UnMergeLines.CLAIM_REFUSED, Arg.code(taken.failure)))
        return taken
    }

    /** The body of [take], for a caller that already holds the delete lock (T9: the lock is not re-entrant, so [take] would deadlock there). */
    @VisibleForTesting
    internal suspend fun takeLocked(context: Context, request: Request): Taken {
        val p = MergeGuard.snapshot(context) ?: return Taken.Refused(MergeFailure.BUSY)
        if (request is Request.Takeover) return takeOver(context, request.kind, request.key)
        if (request is Request.UnMerge && RunJournal.fileOf(context.filesDir, RunJournal.Kind.UNMERGE, request.merged).exists()) {
            return takeOver(context, RunJournal.Kind.UNMERGE, request.merged)
        }
        val names: List<String> = when (request) {
            is Request.Merge -> request.inputs
            is Request.UnMerge -> {
                // A manifest read that throws is not "busy": it propagates, and MergeService.unMerge tells it as step 1 (nothing claimed yet).
                val parts = RecordingDatabase.get(context).mergePartDao().partsOf(request.merged)
                if (parts.isEmpty()) return Taken.Refused(MergeFailure.NOT_A_MERGE)
                listOf(request.merged) + parts.map { it.partName }
            }
            is Request.Takeover -> return Taken.Gone
        }
        refusalOf(context, names, p)?.let { return Taken.Refused(it) }
        val journal = when (request) {
            is Request.Merge -> {
                val output = freeName(context, request.inputs.first(), p, request.folderNames) ?: return Taken.Refused(MergeFailure.NAME_UNAVAILABLE)
                RunJournal.Journal(
                    RunJournal.Kind.MERGE, output,
                    names = request.inputs.map { RunJournal.Named(RunJournal.Role.INPUT, it) } + RunJournal.Named(RunJournal.Role.OUTPUT, output),
                )
            }
            else -> RunJournal.Journal(
                RunJournal.Kind.UNMERGE, names.first(),
                names = listOf(RunJournal.Named(RunJournal.Role.MERGED, names.first())) + names.drop(1).map { RunJournal.Named(RunJournal.Role.PART, it) },
            )
        }
        val fileName = RunJournal.fileNameOf(journal.kind, journal.key)
        val claim = CallBusy.claim(journal.nameSet, fileName) ?: return Taken.Refused(MergeFailure.UNMERGE_RUNNING)
        try {
            RunJournal.write(context.filesDir, journal)
        } catch (e: IOException) {
            CallBusy.release(claim)
            log(context, SafeLine.of(UnMergeLines.RUN_JOURNAL_WRITE_FAILED, Arg.count(0)))
            return Taken.Refused(MergeFailure.STORAGE)
        }
        log(context, SafeLine.of(UnMergeLines.RUN_CLAIMED, Arg.code(journal.kind)))
        return Taken.Ok(Held(journal, claim, takeover = false))
    }

    /** Why a fresh claim on [names] is refused, or null. Asked inside the delete lock. */
    private suspend fun refusalOf(context: Context, names: List<String>, p: MergeGuard.Snapshot): MergeFailure? {
        if (names.any { !RunJournal.journalable(it) }) return MergeFailure.NAME_UNAVAILABLE
        if (names.any { p.holds(it) || CallBusy.isBusy(it) }) return MergeFailure.UNMERGE_RUNNING
        val trash = TrashedKeys.snapshotOrNull(context) ?: return MergeFailure.BUSY
        if (names.any { trash.holdsName(it) }) return MergeFailure.NOT_AVAILABLE
        val pending = runCatchingSuspend {
            val dao = RecordingDatabase.get(context).pendingUserDeleteDao()
            names.any { dao.find(it) != null }
        }.getOrNull() ?: return MergeFailure.BUSY
        return if (pending) MergeFailure.BEING_DELETED else null
    }

    /**
     * A takeover of the journal [kind]/[key]: allowed when every one of its names is held through that journal only, and none is in a
     * live claim. It writes nothing new.
     */
    private suspend fun takeOver(context: Context, kind: RunJournal.Kind, key: String): Taken {
        val fileName = RunJournal.fileNameOf(kind, key)
        val journal = RunJournal.find(context.filesDir, kind, key) ?: return Taken.Gone
        val views = MergeGuard.views(context) ?: return Taken.Refused(MergeFailure.BUSY)
        val others = views.filterKeys { it != fileName }.values.flatMapTo(HashSet()) { it.names }
        if (journal.nameSet.any { CallBusy.isBusy(it) || com.baba.callvault.services.recording.aftercall.AfterCallPolicy.isHeldFile(it, others) }) {
            return Taken.Refused(MergeFailure.UNMERGE_RUNNING)
        }
        val claim = CallBusy.claim(journal.nameSet, fileName) ?: return Taken.Refused(MergeFailure.UNMERGE_RUNNING)
        return Taken.Ok(Held(journal, claim, takeover = true))
    }

    /**
     * Gives the claim back, always from a `finally` (kotlin L1), and never cancelled half-way. Inside the delete lock: the journal is
     * deleted for [Release.CLEAR], or for [Release.UNTOUCHED] when nothing was touched; then the names leave [CallBusy]. A journal that
     * could not be deleted keeps its names held and is told (`RUN_JOURNAL_NOT_CLEARED`); the card shows it and the next resume settles it.
     * True when the journal is gone (the caller may then route, D10).
     */
    suspend fun release(context: Context, held: Held, verdict: Release): Boolean = withContext(NonCancellable) {
        RecordingDeleter.withDeleteLock {
            try {
                val drop = when (verdict) {
                    Release.CLEAR -> true
                    Release.UNTOUCHED -> RunJournal.find(context.filesDir, held.kind, held.key)?.touched == false
                    Release.KEEP -> false
                }
                when {
                    !drop -> false
                    RunJournal.delete(context.filesDir, held.kind, held.key) -> true.also {
                        log(context, SafeLine.of(UnMergeLines.RUN_CLEARED, Arg.code(held.kind)))
                    }
                    else -> false.also { log(context, SafeLine.of(UnMergeLines.RUN_JOURNAL_NOT_CLEARED)) }
                }
            } finally {
                CallBusy.release(held.claim)
            }
        }
    }

    /** Marks [held]'s drain as over: the run may now read its rows (D5). */
    fun activate(held: Held) = CallBusy.activate(held.claim)

    /**
     * The merge output name (D3): the primary's stem with its millisecond nudged, free of rows, P, live claims and the names in the
     * recordings folder (F11). Null when all 999 are taken: never the primary's own name (a rollback would cascade the input's notes).
     * A folder that could not be listed is told (`FREENAME_LISTING_FAILED`) and does not refuse the merge (N6).
     */
    private suspend fun freeName(context: Context, primaryName: String, p: MergeGuard.Snapshot, folderNames: Set<String>?): String? {
        if (folderNames == null) log(context, SafeLine.of(UnMergeLines.FREENAME_LISTING_FAILED))
        val dao = RecordingDatabase.get(context).recordingDao()
        val dot = primaryName.lastIndexOf('.')
        val stem = if (dot > 0) primaryName.substring(0, dot) else primaryName
        val ext = if (dot > 0) primaryName.substring(dot) else ""
        for (bump in 1..MAX_BUMPS) {
            val candidate = MergeNaming.bumpedStem(stem, bump) + ext
            if (candidate == primaryName || candidate in p.names || CallBusy.isBusy(candidate)) continue
            if (folderNames != null && candidate in folderNames) continue
            if (dao.findByName(candidate) == null) return candidate
        }
        return null
    }

    private const val MAX_BUMPS = 999

    private fun log(context: Context, line: SafeLine) {
        runCatching { CallEndLog.record(context, line) }
    }
}
