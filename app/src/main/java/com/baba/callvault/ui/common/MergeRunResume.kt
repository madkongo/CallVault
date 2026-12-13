/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import com.baba.callvault.data.merge.MergeResume
import com.baba.callvault.data.merge.RunClaim
import com.baba.callvault.data.merge.RunJournal
import com.baba.callvault.data.merge.RunRoute
import com.baba.callvault.data.merge.UnMergeRun
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/**
 * The resume of a merge journal (BabApps #582, design D9), by its step, under a takeover claim:
 *  - CLAIMED, JOINING: nothing of the person's changed; the staging file goes and so does the journal;
 *  - PUBLISHING, PUBLISHED: the rollback ([MergeResume.rollback]); the output was hidden the whole time (D17);
 *  - CATALOGUED: forward ([MergeResume.forward]): the inputs still listed are retired.
 * Each attempt is counted BEFORE it starts; the third that fails parks the journal (the Home card shows it, with Stop).
 */
internal object MergeRunResume {

    suspend fun finish(context: Context, key: String) {
        val state = UnMergeRun.resumeStateOf(context.filesDir, key, RunJournal.Kind.MERGE) ?: return RunResume.gone(context)
        if (state.attempts >= UnMergeRun.MAX_RESUME_ATTEMPTS) return park(context, key, RunResume.Parked.OUT_OF_ATTEMPTS)
        val held = when (val taken = RunClaim.take(context, RunClaim.Request.Takeover(RunJournal.Kind.MERGE, key))) {
            is RunClaim.Taken.Ok -> taken.held
            is RunClaim.Taken.Refused -> return CallEndLog.record(context, SafeLine.of(UnMergeLines.CLAIM_REFUSED, Arg.code(taken.failure)))
            RunClaim.Taken.Gone -> return RunResume.gone(context)
        }
        var verdict = RunClaim.Release.KEEP
        var retired: Set<String> = emptySet()
        var count = 0
        try {
            count = when (val begun = UnMergeRun.beginAttempt(context.filesDir, key, RunJournal.Kind.MERGE)) {
                is UnMergeRun.Begun.Counted -> begun.count
                UnMergeRun.Begun.NoJournal -> return RunResume.gone(context)
                UnMergeRun.Begun.WriteFailed -> return CallEndLog.record(context, SafeLine.of(UnMergeLines.ATTEMPT_NOT_COUNTED))
            }
            CallEndLog.record(context, SafeLine.of(UnMergeLines.RESUMING, Arg.count(count), Arg.count(UnMergeRun.MAX_RESUME_ATTEMPTS)))
            val j = RunJournal.find(context.filesDir, RunJournal.Kind.MERGE, key) ?: return RunResume.gone(context)
            verdict = withContext(NonCancellable) { settle(context, j) { retired = it } }
            if (verdict == RunClaim.Release.KEEP && count >= UnMergeRun.MAX_RESUME_ATTEMPTS) park(context, key, RunResume.Parked.OUT_OF_ATTEMPTS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(STEP), Arg.cls(e)))
            if (count >= UnMergeRun.MAX_RESUME_ATTEMPTS) park(context, key, RunResume.Parked.OUT_OF_ATTEMPTS)
        } finally {
            withContext(NonCancellable) {
                if (RunClaim.release(context, held, verdict)) RunRoute.afterRelease(context, held.names, retired, listOf(key))
            }
        }
    }

    /** Acts on [j]'s step (see the class comment); the release verdict: CLEAR once the library is consistent again, else KEEP. */
    internal suspend fun settle(context: Context, j: RunJournal.Journal, onRetired: (Set<String>) -> Unit = {}): RunClaim.Release = when {
        j.step <= RunJournal.Step.JOINING -> {
            j.staging?.let { File(it).delete() }
            CallEndLog.record(context, SafeLine.of(UnMergeLines.MERGE_INTERRUPTED_NOTHING_CHANGED))
            RunClaim.Release.CLEAR
        }
        j.step < RunJournal.Step.CATALOGUED -> {
            val undo = MergeResume.rollback(context, j)
            when {
                undo.refused -> {
                    park(context, j.key, RunResume.Parked.PART_MISSING)
                    RunClaim.Release.KEEP
                }
                undo.complete -> {
                    CallEndLog.record(context, MergeResume.rolledBackLine(undo))
                    RunClaim.Release.CLEAR
                }
                else -> RunClaim.Release.KEEP
            }
        }
        else -> {
            val retired = MergeResume.forward(context, j)
            onRetired(retired)
            CallEndLog.record(context, SafeLine.of(UnMergeLines.MERGE_FINISHED_ON_START, Arg.count(retired.size)))
            RunClaim.Release.CLEAR
        }
    }

    /** Nothing more is done automatically for this merge journal: one line, the journal marked parked; the Home card shows it with Stop. */
    suspend fun park(context: Context, key: String, why: RunResume.Parked) {
        CallEndLog.record(context, SafeLine.of(UnMergeLines.GIVING_UP, Arg.code(why)))
        if (!UnMergeRun.setParked(context.filesDir, key, true, RunJournal.Kind.MERGE)) CallEndLog.record(context, SafeLine.of(UnMergeLines.PARK_NOT_MARKED))
    }

    private const val STEP = 8
}
