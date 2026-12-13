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
import com.baba.callvault.data.merge.RunJournal
import com.baba.callvault.data.merge.MergeGuard
import kotlinx.coroutines.launch
import com.baba.callvault.data.recordings.RecordingsRepository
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
 * never run again by this code, the person told ONCE (the notice) and for as long as it is parked (the Home card, whatever the state of the
 * notification). A call that never ends: each app start waits up to [MAX_POSTPONES] x [callMaxPolls] x [callPollMs] (3 hours) and spends
 * nothing; after [MAX_WAIT_STARTS] starts in a row that waited it out, the journal is parked the same way. A freeze waits and spends nothing.
 */
/** Round 4's name, kept for the tests and the git history (design D9). */
typealias UnMergeResume = RunResume

object RunResume {

    /** How often the resume looks again while a call is up, and how many times per look (an hour); it looks up to [MAX_POSTPONES] times per start. */
    internal var callPollMs = 30_000L
    internal var callMaxPolls = 120

    /** Looks at a call-free moment per start: up to 3 x 1 hour of waiting, at most, in one app start. */
    private const val MAX_POSTPONES = 3

    /** App starts in a row that waited out the whole call-wait before the un-merge is parked (the call never ends, or the phone is never free). */
    internal const val MAX_WAIT_STARTS = 3
    private const val RETIRE_STEP = 5

    /** Why an un-merge is not attempted at all; the always-on line says which. */
    enum class Parked { OUT_OF_ATTEMPTS, NO_FOLDER, NOT_ON_PHONE, PART_MISSING, CALL_NEVER_ENDS }

    /** Why the resume waits without spending an attempt. */
    enum class Waiting { CALL, FROZEN }

    /**
     * At app start (D11, D16): removes every work folder no live run owns, every `*.new` journal temp file, and merge downloads older than
     * this process; creates the journal folder (a missing folder is an empty set, N1). Never throws.
     */
    suspend fun sweepLeftovers(context: Context) {
        try {
            val removed = withContext(Dispatchers.IO) {
                RunJournal.folder(context.filesDir).mkdirs()
                val temps = RunJournal.folder(context.filesDir).listFiles().orEmpty().filter { it.name.endsWith(RunJournal.TEMP_SUFFIX) }.count { it.delete() }
                val started = android.os.Process.getStartUptimeMillis().let { System.currentTimeMillis() - (android.os.SystemClock.uptimeMillis() - it) }
                val downloads = java.io.File(context.cacheDir, "merge-temp").listFiles().orEmpty().filter { it.lastModified() < started }.count { it.delete() }
                UnMergeRun.sweepLeftovers(context.filesDir) + temps + downloads
            }
            MergeGuard.snapshot(context) // loads P (and imports round-4 journals) early, so the hidden outputs are known before the lists read them
            if (removed > 0) CallEndLog.record(context, SafeLine.of(UnMergeLines.SWEPT, Arg.count(removed)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(0), Arg.cls(e)))
        }
    }

    /**
     * D9: ONE call wait for all journals (never one per journal), holding no claim and no lease; then the merge journals first, then the
     * un-merges, each under a takeover claim taken fresh. A call that comes up between two journals ends this start's work; every journal
     * not attempted gets one counted wait (the third in a row parks it).
     */
    suspend fun run(context: Context) {
        try {
            withContext(Dispatchers.IO) {
                val merges = UnMergeRun.pendingNames(context.filesDir, RunJournal.Kind.MERGE)
                val unMerges = UnMergeRun.pendingNames(context.filesDir, RunJournal.Kind.UNMERGE)
                if (merges.isEmpty() && unMerges.isEmpty()) return@withContext
                when (waitingFor(context)) {
                    Waiting.FROZEN -> return@withContext CallEndLog.record(context, SafeLine.of(UnMergeLines.WAITING, Arg.code(Waiting.FROZEN)))
                    Waiting.CALL -> {
                        merges.forEach { waiting(context, it, Waiting.CALL, RunJournal.Kind.MERGE) }
                        unMerges.forEach { waiting(context, it, Waiting.CALL, RunJournal.Kind.UNMERGE) }
                        return@withContext
                    }
                    null -> Unit
                }
                val queue = merges.map { RunJournal.Kind.MERGE to it } + unMerges.map { RunJournal.Kind.UNMERGE to it }
                for ((i, entry) in queue.withIndex()) {
                    if (callUp(context)) {
                        queue.drop(i).forEach { (kind, key) -> waiting(context, key, Waiting.CALL, kind) }
                        return@withContext
                    }
                    if (entry.first == RunJournal.Kind.MERGE) MergeRunResume.finish(context, entry.second) else finish(context, entry.second)
                }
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
        UnMergeParked.settleUnderTakeover(context, name)
    }

    private suspend fun attempt(context: Context, name: String, hasRow: Boolean, localCopy: Boolean) {
        val state = UnMergeRun.resumeStateOf(context.filesDir, name) ?: return gone(context)
        if (state.attempts >= UnMergeRun.MAX_RESUME_ATTEMPTS) return park(context, name, Parked.OUT_OF_ATTEMPTS)
        blockedBy(context, name, hasRow, localCopy)?.let { return park(context, name, it) }
        repeat(1) {
            val count = when (val begun = UnMergeRun.beginAttempt(context.filesDir, name)) {
                is UnMergeRun.Begun.Counted -> begun.count
                // The person's own un-merge finished (or the merged call was deleted) since the look above: nothing is left to resume.
                UnMergeRun.Begun.NoJournal -> return gone(context)
                // An attempt that cannot be counted could never be stopped: not made.
                UnMergeRun.Begun.WriteFailed -> return CallEndLog.record(context, SafeLine.of(UnMergeLines.ATTEMPT_NOT_COUNTED))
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
                    when (UnMergeRun.refundAttempt(context.filesDir, name)) {
                        UnMergeRun.Refund.GIVEN_BACK -> Unit
                        UnMergeRun.Refund.NO_JOURNAL -> return gone(context)
                        UnMergeRun.Refund.WRITE_FAILED -> CallEndLog.record(context, SafeLine.of(UnMergeLines.REFUND_FAILED))
                    }
                    if (failure == MergeFailure.UNMERGE_RUNNING) return
                    if (failure == MergeFailure.FROZEN) return waiting(context, name, Waiting.FROZEN)
                }
                else -> {
                    CallEndLog.record(context, SafeLine.of(UnMergeLines.ATTEMPT_FAILED, Arg.count(count), Arg.code(failure)))
                    if (count >= UnMergeRun.MAX_RESUME_ATTEMPTS) park(context, name, Parked.OUT_OF_ATTEMPTS)
                    return
                }
            }
        }
        waiting(context, name, Waiting.CALL)
    }

    /** True while a call is active or ringing, or unknown. */
    internal fun callUp(context: Context): Boolean = !UpdateCallGate.callFree(context, WAIT_LABEL)

    /**
     * D9: one counted attempt for [key] a minute from now, on the process scope: a run that ended KEEP in a live process is not left held
     * until the next app start, which may be days away. Bounded by the journal's attempt budget.
     */
    internal fun soon(context: Context, kind: RunJournal.Kind, key: String) {
        val app = context.applicationContext
        com.baba.callvault.ProcessScope.scope.launch {
            delay(SOON_DELAY_MS)
            CallEndLog.record(app, SafeLine.of(UnMergeLines.RUN_SOON))
            try {
                if (kind == RunJournal.Kind.MERGE) MergeRunResume.finish(app, key) else finish(app, key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CallEndLog.record(app, SafeLine.of(UnMergeLines.THREW, Arg.count(0), Arg.cls(e)))
            }
        }
    }

    internal var SOON_DELAY_MS = 60_000L

    internal fun gone(context: Context) = CallEndLog.record(context, SafeLine.of(UnMergeLines.JOURNAL_GONE))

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

    internal suspend fun waitingFor(context: Context): Waiting? {
        if (DistributionFreeze.active(context)) return Waiting.FROZEN
        repeat(MAX_POSTPONES * callMaxPolls + 1) { i ->
            if (UpdateCallGate.callFree(context, WAIT_LABEL)) return null
            if (i < MAX_POSTPONES * callMaxPolls) delay(callPollMs)
        }
        return Waiting.CALL
    }

    /** What the call gate calls this caller in its debug line (this is not an update install). */
    private const val WAIT_LABEL = "an un-merge"

    /**
     * The resume waits and spends nothing. A wait that outlasted a whole call-wait is counted in the journal; the [MAX_WAIT_STARTS]th in a
     * row parks it, so a call (or a gate) that never clears is told rather than waited on for ever.
     */
    internal suspend fun waiting(context: Context, name: String, why: Waiting, kind: RunJournal.Kind = RunJournal.Kind.UNMERGE) {
        CallEndLog.record(context, SafeLine.of(UnMergeLines.WAITING, Arg.code(why)))
        if (why != Waiting.CALL) return
        val waits = UnMergeRun.noteWait(context.filesDir, name, kind) ?: return
        CallEndLog.record(context, SafeLine.of(UnMergeLines.WAIT_COUNTED, Arg.count(waits), Arg.count(MAX_WAIT_STARTS)))
        if (waits < MAX_WAIT_STARTS) return
        if (kind == RunJournal.Kind.MERGE) MergeRunResume.park(context, name, Parked.CALL_NEVER_ENDS) else park(context, name, Parked.CALL_NEVER_ENDS)
    }

    /**
     * Nothing more is done for this journal: one always-on line, the journal marked parked (the Home card shows it from now), and the
     * person is told once by notification. The notice counts as told only when it was posted: with no permission or the channel off the
     * next start tries again, and the card is what shows meanwhile. Nothing is deleted here. A journal with nothing left to finish is dropped.
     */
    private suspend fun park(context: Context, name: String, why: Parked) {
        val item = UnMergeParked.stateOf(context, name)?.let { UnMergeParked.Item(name, RecordingsRepository.labelFor(context, name), it) }
            ?: return UnMergeParked.settleUnderTakeover(context, name)
        CallEndLog.record(context, SafeLine.of(UnMergeLines.GIVING_UP, Arg.code(why)))
        if (!UnMergeRun.setParked(context.filesDir, name, true)) CallEndLog.record(context, SafeLine.of(UnMergeLines.PARK_NOT_MARKED))
        val state = UnMergeRun.resumeStateOf(context.filesDir, name)
        if (state == null || state.noticed) return
        if (UnMergeStuckNotice.show(context, item) == UnMergeStuckNotice.Shown.POSTED) UnMergeRun.markNoticed(context.filesDir, name)
    }
}
