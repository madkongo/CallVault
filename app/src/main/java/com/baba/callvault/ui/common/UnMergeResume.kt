/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.merge.MergeFailure
import com.baba.callvault.data.merge.MergeMetadata
import com.baba.callvault.data.merge.MergeService
import com.baba.callvault.data.merge.UnMergeRows
import com.baba.callvault.data.merge.UnMergeRun
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.settings.DistributionFreeze
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.updates.UpdateCallGate
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * At app start: finishes an un-merge a dead process left half-way (BabApps #582, review rounds 2 and 3).
 *
 * A journal exists only after an un-merge published its first part, so its presence means the run did not end. What is left depends on
 * where it died:
 *  - the merged call still has its manifest: restored parts may sit beside it, so the un-merge is run again ([MergeService.unMerge] reuses
 *    what is published and catalogued, and the merged call goes last). It is finished automatically rather than offered, because the person
 *    already asked for exactly this and confirmed it and the re-run is idempotent (a part is reused only when its bytes match).
 *  - the merged call and its manifest are gone: the calls are back and only the merged call's own leftover data may remain; it is cleared,
 *    quietly (nothing for the person to decide or do).
 *  - the merged call is there but its manifest is not: nothing to finish; the record is dropped.
 *
 * It never repeats a failure that does not clear. Rate with a precondition that never comes (no folder, the file gone, a part deleted): zero
 * attempts, one notice, one always-on line per app start. Rate with an attempt that always fails: [UnMergeRun.MAX_RESUME_ATTEMPTS] attempts
 * in all (one per app start, counted in the journal BEFORE the attempt, so an Error or a kill counts), then the journal is parked: kept,
 * never run again by this code, and the person is told ONCE that the un-merge could not be finished and that every call and the original
 * are kept. No attempt while a call is active or ringing, or while the distribution is frozen: that waits, and spends nothing.
 */
object UnMergeResume {

    /** How often the resume looks again while a call is up, and how many times at most per start (an hour), then it gives up for this start. */
    internal var callPollMs = 30_000L
    internal var callMaxPolls = 120

    private const val MAX_POSTPONES = 3
    private const val RETIRE_STEP = 5

    /** Why an un-merge is not attempted at all; the always-on line says which. */
    enum class Parked { OUT_OF_ATTEMPTS, NO_FOLDER, NOT_ON_PHONE, PART_MISSING }

    /** Why the resume waits without spending an attempt. */
    enum class Waiting { CALL, FROZEN }

    /** At app start: removes the working folders of runs that died before they published anything and have no journal. Never throws. */
    suspend fun sweepLeftovers(context: Context) {
        try {
            val removed = withContext(Dispatchers.IO) { UnMergeRun.sweepLeftovers(context.filesDir) }
            if (removed > 0) CallEndLog.record(context, SafeLine.of(UnMergeLines.SWEPT, Arg.count(removed)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(0), Arg.cls(e)))
        }
    }

    suspend fun run(context: Context) {
        try {
            withContext(Dispatchers.IO) {
                for (name in UnMergeRun.pendingNames(context.filesDir)) finish(context, name)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(0), Arg.cls(e)))
        }
    }

    private suspend fun finish(context: Context, name: String) {
        val db = RecordingDatabase.get(context)
        val hasManifest = db.mergePartDao().partsOf(name).isNotEmpty()
        val row = db.recordingDao().findByName(name)
        if (hasManifest) {
            attempt(context, name, hasRow = row != null, localCopy = row?.localUri != null)
            return
        }
        if (row == null) {
            try {
                MergeMetadata.onUnMerge(context, name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(RETIRE_STEP), Arg.cls(e)))
                return // the journal stays: the next start tries again
            }
        }
        CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_DROPPED))
        if (!UnMergeRun.dropJournal(context.filesDir, name)) CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_NOT_CLEARED))
    }

    private suspend fun attempt(context: Context, name: String, hasRow: Boolean, localCopy: Boolean) {
        val state = UnMergeRun.resumeStateOf(context.filesDir, name) ?: return
        if (state.attempts >= UnMergeRun.MAX_RESUME_ATTEMPTS) return park(context, name, Parked.OUT_OF_ATTEMPTS, rowGone = !hasRow)
        blockedBy(context, name, hasRow, localCopy)?.let { return park(context, name, it, rowGone = !hasRow) }
        repeat(MAX_POSTPONES) {
            waitingFor(context)?.let { return waiting(context, it) }
            val count = UnMergeRun.beginAttempt(context.filesDir, name)
            if (count == null) {
                // An attempt that cannot be counted could never be stopped: not made.
                CallEndLog.record(context, SafeLine.of(UnMergeLines.ATTEMPT_NOT_COUNTED))
                return
            }
            CallEndLog.record(context, SafeLine.of(UnMergeLines.RESUMING, Arg.count(count), Arg.count(UnMergeRun.MAX_RESUME_ATTEMPTS)))
            val failure = when (val outcome = MergeService.unMerge(context, name, deferToCalls = true)) {
                is MergeService.Outcome.Refused -> outcome.failure
                is MergeService.Outcome.Failed -> outcome.failure
                else -> null
            }
            when (failure) {
                null -> return UnMergeUnseen.tell(context, null)
                MergeFailure.CALL_ACTIVE, MergeFailure.FROZEN, MergeFailure.UNMERGE_RUNNING -> {
                    // Not a real attempt: the call, the freeze or the person's own un-merge came first. It is given back.
                    UnMergeRun.refundAttempt(context.filesDir, name)
                    if (failure == MergeFailure.UNMERGE_RUNNING) return
                    if (failure == MergeFailure.FROZEN) return waiting(context, Waiting.FROZEN)
                }
                else -> {
                    CallEndLog.record(context, SafeLine.of(UnMergeLines.ATTEMPT_FAILED, Arg.count(count), Arg.code(failure)))
                    if (count >= UnMergeRun.MAX_RESUME_ATTEMPTS) park(context, name, Parked.OUT_OF_ATTEMPTS, rowGone = !hasRow)
                    return
                }
            }
        }
        CallEndLog.record(context, SafeLine.of(UnMergeLines.WAITING, Arg.code(Waiting.CALL)))
    }

    /** What would make an attempt pointless, read BEFORE it is counted; null when nothing does. */
    private suspend fun blockedBy(context: Context, name: String, hasRow: Boolean, localCopy: Boolean): Parked? {
        if (hasRow) {
            if (!localCopy) return Parked.NOT_ON_PHONE
            if (AppPreferences(context).getRecordingFolderUri() == null) return Parked.NO_FOLDER
            return null
        }
        // The merged call's row is gone: only the retirement is left, which needs every part catalogued and intact.
        val parts = RecordingDatabase.get(context).mergePartDao().partsOf(name)
        return if (parts.all { UnMergeRows.originalStillMatches(context, it) }) null else Parked.PART_MISSING
    }

    private suspend fun waitingFor(context: Context): Waiting? {
        if (DistributionFreeze.active(context)) return Waiting.FROZEN
        repeat(callMaxPolls + 1) { i ->
            if (UpdateCallGate.callFree(context)) return null
            if (i < callMaxPolls) delay(callPollMs)
        }
        return Waiting.CALL
    }

    private fun waiting(context: Context, why: Waiting) = CallEndLog.record(context, SafeLine.of(UnMergeLines.WAITING, Arg.code(why)))

    /**
     * Nothing more is done for this journal: one always-on line, and the person is told once. Nothing is deleted. [rowGone]: the merged call's
     * own row was already removed by an earlier run, so the words must not say the joined recording is kept.
     */
    private fun park(context: Context, name: String, why: Parked, rowGone: Boolean) {
        CallEndLog.record(context, SafeLine.of(UnMergeLines.GIVING_UP, Arg.code(why)))
        val state = UnMergeRun.resumeStateOf(context.filesDir, name)
        if (state == null || state.noticed) return
        if (UnMergeStuckNotice.show(context, name, rowGone)) UnMergeRun.markNoticed(context.filesDir, name)
    }
}
