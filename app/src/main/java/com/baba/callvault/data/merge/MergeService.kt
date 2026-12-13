/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.R
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.userdata.CarryPlan
import com.baba.callvault.data.userdata.CarrySide
import com.baba.callvault.data.userdata.UserDataCarrier
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.updates.UpdateCallGate
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.utils.AppLogger
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Turns several calls into one recording, and takes one back apart.
 *
 * The audio work lives in [AudioConcat] and [AudioSplit]; this is the part that decides what happens
 * to files on disk and rows in the catalog, and it exists mostly to get one ordering right.
 *
 * 🚨 **Verify, then delete. Never the other way round.** A merge writes to app-private staging first,
 * re-opens that staged file and counts its frames against what was put in, and only deletes the
 * original calls once that agrees. The staged file is complete and checked before anything the user
 * owns is touched, so a muxer that silently truncated cannot cost a conversation. If any step before
 * the delete fails, nothing has been lost and the merge simply reports why.
 *
 * Deleting the originals is safe because the merged file *contains* them: the join copies encoded
 * frames without re-encoding, so [unMerge] cuts them back out exactly. That is proven by
 * `MergeRoundTripTest`, and if that test ever fails this class must stop deleting.
 */
/** The visible stages of a merge, surfaced to the progress dialog. Download/clean-up only appear
 *  when a Drive-only part had to be pulled down first; a plain local merge goes straight to MERGING. */
enum class MergePhase { DOWNLOADING, MERGING, DELETING_TEMP, COMPLETED, /** BabApps #582 D5: a copy of a call to Drive finishes first. */ WAITING_FOR_DRIVE }

object MergeService {

    private const val TAG = "CV:Merge"

    /** Which part of an un-merge threw, for the always-on line: before anything was cut, the publish loop, the catalogue and carry, the retirement. */
    private const val EARLY_STEP = 1
    private const val PUBLISH_STEP = 3
    private const val CATALOGUE_STEP = 4
    private const val RETIRE_STEP = 5

    /** What the call gate calls this caller in its debug line (it is not an update install). */
    private const val CALL_WAIT_LABEL = "the un-merge"

    sealed interface Outcome {
        /** [partCount] is the flattened count — chaining a merged call contributes all of its parts. */
        data class Merged(val mergedName: String, val partCount: Int) : Outcome

        /** The calls cannot be joined as they are, with a reason fit to show someone. */
        data class Refused(val failure: MergeFailure, val reason: String = failure.log) : Outcome

        /** [restored] calls are back, and the merged recording is gone. */
        data class UnMerged(val restored: Int) : Outcome

        /** Something went wrong; nothing was deleted. */
        data class Failed(val failure: MergeFailure, val reason: String = failure.log) : Outcome
    }

    /** How long a merge waits for earlier note and tag saves before it refuses with [MergeFailure.BUSY] (G11-A). */
    private const val NOTES_BARRIER_MS = 10_000L

    /**
     * Waits until every note and tag save queued before this point has landed (G11-A, #268 M5), bounded. A merge moves
     * notes between names; a queued save under an old name landing after the move would bring a note back. On the bound
     * nothing starts: BUSY, "try again in a moment". A timeout is UNKNOWN, never "settled".
     */
    internal suspend fun notesSettled(context: Context): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(NOTES_BARRIER_MS) { com.baba.callvault.data.UserWrites.barrier(context).await() } != null

    /**
     * Joins [primaryName] and [thenNames] into one recording, in exactly that order.
     *
     * The order is the user's — the order they ticked the calls — and is not sorted here. The merged
     * recording inherits the primary's identity, so it keeps its date, direction and number.
     */
    suspend fun merge(
        context: Context,
        primaryName: String,
        thenNames: List<String>,
        /** Called with each call's index as it is joined, for the progress dialog. */
        onPartProgress: (Int) -> Unit = {},
        /** Called as the merge moves between phases (download → merge → clean up), for the progress dialog. */
        onPhase: (MergePhase) -> Unit = {},
    ): Outcome = MergeJoin.merge(context, primaryName, thenNames, onPartProgress, onPhase) // BabApps #582 D6: journaled, resumable

    /** Carries each merged input's own user data onto [mergedName]. True when there was nothing to carry or it all arrived. */
    internal suspend fun carryMergedInputs(
        context: Context,
        db: RecordingDatabase,
        entries: List<RecordingEntry>,
        boundaries: List<AudioConcat.PartBoundary>,
        mergedName: String,
    ): Boolean {
        val sides = entries.mapIndexedNotNull { i, entry ->
            if (db.mergePartDao().partsOf(entry.displayName).isEmpty()) null
            else CarrySide(entry.displayName, boundaries[i].startTimeUs / 1000, boundaries[i].durationUs / 1000)
        }
        if (sides.isEmpty()) return true
        return UserDataCarrier.carry(context, from = sides, to = listOf(CarrySide(mergedName)), plan = CarryPlan.MERGE)
    }

    /**
     * Pulls a Drive-only recording down to an app-private cache file so the frame-copy join can read
     * it by file descriptor. Returns null (not throwing) on any read/write failure — offline, a gone
     * Drive file — so the caller can report an honest "couldn't download" rather than crash the merge.
     */
    internal fun downloadToCache(context: Context, driveUri: Uri, displayName: String): File? = runCatching {
        val dir = File(context.cacheDir, "merge-temp").apply { mkdirs() }
        // Unique per attempt so two merges of the same call cannot collide on the cache file.
        val temp = File(dir, "${System.nanoTime()}-$displayName")
        // The copy itself lives in DriveTempCopy since G10-F2 (the transcription tap uses it too); the merge keeps its own folder.
        if (!com.baba.callvault.data.recordings.DriveTempCopy.fetch(context, driveUri, temp)) return null
        temp
    }.getOrElse { e ->
        AppLogger.w(TAG, "Could not download '$displayName' from Drive for merge: ${e.message}")
        null
    }

    /**
     * Cuts [mergedName] back into the calls it was made from and removes it.
     *
     * Returns every original, not the things that were ticked: a merge of an already-merged call was
     * flattened, so its parts are originals too. The confirmation shown before this runs lists them,
     * because "I merged two and got three back" is otherwise a genuine surprise.
     *
     * Outlives its screen the way [merge] does (BabApps #582): cutting touches nothing of the user's and a cancelled caller stops it
     * there, but from the first publish to the last catalogue row the work runs under [NonCancellable], so a cancelled caller can never
     * leave restored parts beside the merged call. Each run cuts into its own folder ([UnMergeRun]), only one merge or un-merge per call
     * runs at a time ([RunClaim]), a run that died is run again without a second copy of a part it had published, and nothing a step
     * throws escapes to the caller: it ends as a [Outcome.Failed] with an always-on line.
     */
    suspend fun unMerge(
        context: Context,
        mergedName: String,
        /** (index, finished) as each part is cut and then restored, for the progress list. */
        onPartProgress: (Int, Boolean) -> Unit = { _, _ -> },
        /**
         * True for the app-start resume: it starts nothing while a call is active or ringing, looks again right before each part is
         * published and before each file of the merged call is deleted, and answers [MergeFailure.CALL_ACTIVE] when one is up (nothing is
         * undone: the journal lets the next run carry on). A person's own un-merge is not held back by a call.
         */
        deferToCalls: Boolean = false,
    ): Outcome {
        // The same gate merge has (G09-A F2): while the distribution is frozen nothing is copied or deleted, the resume included.
        if (FreezeGate.holds(context, FrozenConsumer.MERGE)) return refused(context, Outcome.Refused(MergeFailure.FROZEN))
        // U1 (BabApps #582 D3, D8): the claim and its journal (the merged name and every manifest part), under the delete lock; a journal
        // left by an earlier run of this un-merge is taken over, never overwritten.
        val taken = try {
            RunClaim.take(context, RunClaim.Request.UnMerge(mergedName))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The manifest read under the claim threw: nothing is claimed and nothing of the user's was touched.
            AppLogger.e(TAG, "Un-merge stopped before anything was changed", e)
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(EARLY_STEP), Arg.cls(e)))
            return Outcome.Failed(MergeFailure.UNMERGE_FAILED)
        }
        val held = when (taken) {
            is RunClaim.Taken.Ok -> taken.held
            is RunClaim.Taken.Refused -> {
                if (taken.failure == MergeFailure.UNMERGE_RUNNING) CallEndLog.record(context, SafeLine.of(UnMergeLines.BUSY))
                return refused(context, Outcome.Refused(taken.failure))
            }
            RunClaim.Taken.Gone -> return refused(context, Outcome.Refused(MergeFailure.UNMERGE_RUNNING))
        }
        var thisRun: UnMergeRun.Run? = null
        try {
            val run = UnMergeRun.begin(context.filesDir, held)
            thisRun = run
            if (run.sweptFolders > 0) CallEndLog.record(context, SafeLine.of(UnMergeLines.SWEPT, Arg.count(run.sweptFolders)))
            // U2. Copies to Drive already running on these calls finish first (D5).
            if (!com.baba.callvault.system.storage.UploadLeases.awaitNone(context, held.names)) {
                return refused(context, Outcome.Refused(MergeFailure.DRIVE_COPY_RUNNING))
            }
            RunClaim.activate(held)
            return unMergeUnderRun(context, run, onPartProgress, deferToCalls)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Before the non-cancellable section nothing of the user's has been touched, and that section answers for itself.
            AppLogger.e(TAG, "Un-merge stopped before anything was changed", e)
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(EARLY_STEP), Arg.cls(e)))
            return Outcome.Failed(MergeFailure.UNMERGE_FAILED)
        } finally {
            withContext(NonCancellable) { endUnMerge(context, held, thisRun) }
        }
    }

    /** The un-merge's `finally` (D3, D10, D11): the work folder, then the release in the delete lock, then the routing; never cancelled. */
    private suspend fun endUnMerge(context: Context, held: RunClaim.Held, run: UnMergeRun.Run?) {
        val folderGone = runCatching { run == null || UnMergeRun.end(run) }.getOrDefault(false)
        if (!folderGone) CallEndLog.record(context, SafeLine.of(UnMergeLines.FOLDER_NOT_REMOVED))
        val verdict = run?.release ?: if (held.takeover) RunClaim.Release.KEEP else RunClaim.Release.UNTOUCHED
        if (!RunClaim.release(context, held, verdict)) return
        com.baba.callvault.ui.common.UnMergeStuckNotice.cancel(context, held.key, com.baba.callvault.ui.common.UnMergeStuckNotice.Why.ENDED)
        val parts = held.journal.namesOf(RunJournal.Role.PART)
        val retired = if (RecordingDatabase.get(context).recordingDao().findByName(held.key) == null) setOf(held.key) else emptySet()
        RunRoute.afterRelease(context, held.names, retired, parts)
    }

    private fun refused(context: Context, outcome: Outcome): Outcome {
        val failure = when (outcome) {
            is Outcome.Refused -> outcome.failure
            is Outcome.Failed -> outcome.failure
            else -> null
        }
        if (failure != null) CallEndLog.record(context, SafeLine.of(UnMergeLines.REFUSED, Arg.code(failure)))
        return outcome
    }

    /** True while a call is active or ringing, or when that cannot be read: an unknown reads as a call. Binder reads, never on the main looper. */
    private fun callUp(context: Context): Boolean = !UpdateCallGate.callFree(context, CALL_WAIT_LABEL)

    private suspend fun unMergeUnderRun(context: Context, run: UnMergeRun.Run, onPartProgress: (Int, Boolean) -> Unit, deferToCalls: Boolean): Outcome {
        val mergedName = run.mergedName
        val db = RecordingDatabase.get(context)
        val allParts = db.mergePartDao().partsOf(mergedName)
        if (allParts.isEmpty()) return refused(context, Outcome.Refused(MergeFailure.NOT_A_MERGE))
        if (!notesSettled(context)) return refused(context, Outcome.Refused(MergeFailure.BUSY))
        // The resume starts nothing during a call, not even the cut.
        if (deferToCalls && callUp(context)) return refused(context, Outcome.Refused(MergeFailure.CALL_ACTIVE))

        // 0. A part whose original is still here (merged with "keep originals") is not restored again: publishing
        //    it would create a "name (1)" duplicate and re-point the original's row at it (C62). Only a part whose
        //    original opens and holds exactly the frames the merge took from it is reused; any doubt restores it.
        val reusedIndexes = allParts.indices.filter { UnMergeRows.originalStillMatches(context, allParts[it]) }.toSet()
        val parts = allParts.filterIndexed { i, _ -> i !in reusedIndexes }
        val indexInAll = allParts.indices.filter { it !in reusedIndexes }

        val entry = db.recordingDao().findByName(mergedName)
        if (entry == null) {
            // An earlier run got as far as removing the merged call's row and died before its manifest went (the manifest goes last).
            // With every part catalogued and intact there is nothing left to restore: finish the retirement.
            if (parts.isNotEmpty()) return refused(context, Outcome.Failed(MergeFailure.NOT_AVAILABLE, "$mergedName is not in the catalog"))
            return withContext(NonCancellable) { finishRetirement(context, run, db, null, allParts.size, deferToCalls) }
        }
        val source = entry.localUri?.let(Uri::parse) ?: return refused(context, Outcome.Refused(MergeFailure.MERGED_NOT_ON_PHONE))
        val folderUri = AppPreferences(context).getRecordingFolderUri() ?: return refused(context, Outcome.Failed(MergeFailure.FOLDER_MISSING))

        if (reusedIndexes.isNotEmpty()) {
            AppLogger.i(TAG, "Un-merging $mergedName: ${reusedIndexes.size} original(s) still present are kept, ${parts.size} restored")
            reusedIndexes.forEach { onPartProgress(it, true) }
        }

        // 1. Cut into this run's own staging folder, so a failure leaves the merged recording untouched. filesDir,
        //    not cacheDir: Android may clear a cache under storage pressure, mid-publish.
        val targets = parts.map { File(run.folder, it.partName) }
        val cuts = parts.map { AudioSplit.Cut(it.frameStart, it.frameCount, it.encoderDelayUs, it.encoderPaddingUs) }
        var splitFailure: Throwable? = null
        if (parts.isNotEmpty()) runCatching {
            context.contentResolver.openFileDescriptor(source, "r")!!.use { pfd ->
                val outs = targets.map { java.io.RandomAccessFile(it, "rw").apply { setLength(0) } }
                try {
                    AudioSplit.split(pfd.fileDescriptor, cuts, outs.map { it.fd }) { onPartProgress(indexInAll[it], false) }
                } finally {
                    outs.forEach { runCatching { it.close() } }
                }
            }
        }.onFailure { splitFailure = it }
        splitFailure?.let {
            AppLogger.e(TAG, "Splitting failed; the merged recording is untouched", it)
            CallEndLog.record(context, SafeLine.of(UnMergeLines.SPLIT_FAILED, Arg.cls(it)))
            return Outcome.Failed(MergeFailure.UNMERGE_FAILED)
        }

        // 2. VERIFY every part before removing the merged file.
        parts.forEachIndexed { i, part ->
            val frames = runCatching { FileInputStream(targets[i]).use { MergeFormat.frameCount(it.fd) } }.getOrDefault(-1)
            if (frames != part.frameCount) {
                AppLogger.e(TAG, "${part.partName}: expected ${part.frameCount} frames, got $frames. Nothing deleted.")
                CallEndLog.record(context, SafeLine.of(UnMergeLines.PART_INCOMPLETE))
                return Outcome.Failed(MergeFailure.UNMERGE_PART_INCOMPLETE)
            }
        }

        // Everything above touched nothing of the user's, so a caller that was cancelled may still stop here. Past this line it may not.
        if (!currentCoroutineContext().isActive) CallEndLog.record(context, SafeLine.of(UnMergeLines.STOPPED_EARLY))
        currentCoroutineContext().ensureActive()

        // Steps 3-5 cannot be cancelled half-way, for the reason merge's steps 4-7 cannot (C92): a cancel after the first part
        // is published would leave restored parts beside the merged call, some catalogued and some not, and tell nobody.
        return withContext(NonCancellable) {
            publishAndRetire(context, run, db, entry, allParts, parts, reusedIndexes, indexInAll, targets, folderUri, onPartProgress, deferToCalls)
        }
    }

    /** Steps 3-5 of [unMerge]: publish every part, catalogue it, move the merged call's data across, then retire the merged call. */
    private suspend fun publishAndRetire(
        context: Context,
        run: UnMergeRun.Run,
        db: RecordingDatabase,
        entry: RecordingEntry,
        allParts: List<MergePartEntry>,
        parts: List<MergePartEntry>,
        reusedIndexes: Set<Int>,
        indexInAll: List<Int>,
        targets: List<File>,
        folderUri: Uri,
        onPartProgress: (Int, Boolean) -> Unit,
        deferToCalls: Boolean,
    ): Outcome {
        val mergedName = run.mergedName
        // 3. Publish every part and read each back at its staged size, while the merged recording is
        //    still there. Any part that does not make it undoes the ones that did, and the merged call,
        //    its manifest and its metadata stay exactly as they were (review C6).
        val mime = mimeFor(mergedName.substringAfterLast('.', "m4a"))
        val published = mutableListOf<Uri>()
        var reusedFromEarlierRun = 0
        val folderDocs = if (run.earlierPending.any { p -> parts.any { it.partName == p } }) MergeResume.folderDocs(context).orEmpty() else emptyMap()
        try {
            parts.forEachIndexed { i, part ->
                val earlier = earlierCopy(context, run, part, targets[i], folderDocs)
                // A call that came up since the last look: nothing more is published now (a part already published stays in the journal).
                val uri = if (earlier != null) earlier else {
                    if (deferToCalls && callUp(context)) return refused(context, Outcome.Refused(MergeFailure.CALL_ACTIVE))
                    // D8: the intent line (PENDING) before the publish; without it on disk nothing is published.
                    if (!run.notePending(part.partName)) {
                        CallEndLog.record(context, SafeLine.of(UnMergeLines.RUN_JOURNAL_WRITE_FAILED, Arg.count(RunJournal.Step.PUBLISHING.ordinal)))
                        null
                    } else publishVerified(context, folderUri, part.partName, mime, targets[i], run)
                }
                if (uri == null) {
                    AppLogger.e(TAG, "Could not restore ${part.partName}; undoing ${published.size} restored part(s), $mergedName kept")
                    val undone = removePublished(context, published, parts)
                    CallEndLog.record(context, SafeLine.of(UnMergeLines.PUBLISH_FAILED, Arg.count(i + 1), Arg.count(parts.size), Arg.flag(undone)))
                    if (undone) clearJournal(context, run)
                    return unMergeFailure("A call could not be restored to your folder", undone, MergeFailure.RESTORE_FAILED, MergeFailure.RESTORE_FAILED_PARTIAL)
                }
                if (earlier != null) reusedFromEarlierRun++
                if (!run.recordPublished(part.partName, uri.toString())) CallEndLog.record(context, SafeLine.of(UnMergeLines.NOTE_FAILED))
                published += uri
                onPartProgress(indexInAll[i], true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val undone = removePublished(context, published, parts)
            AppLogger.e(TAG, "Restoring a part threw; undoing ${published.size} restored part(s), $mergedName kept", e)
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(PUBLISH_STEP), Arg.cls(e)))
            if (undone) clearJournal(context, run)
            return unMergeFailure("A call could not be restored to your folder", undone, MergeFailure.RESTORE_FAILED, MergeFailure.RESTORE_FAILED_PARTIAL)
        }
        val reusedFromJournal = reusedIndexes.map { allParts[it] }.filter { it.partName in run.earlierPublished }
        if (reusedFromEarlierRun + reusedFromJournal.size > 0) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.RESUMED, Arg.count(reusedFromEarlierRun + reusedFromJournal.size)))
        }

        // From here the parts are in the user's folder. Nothing below undoes a file: a throw keeps the merged call (or, once its
        // retirement began, says so) and running the un-merge again reuses what is catalogued and in the folder.
        try {
            return catalogueAndRetire(context, run, db, entry, allParts, parts, published, reusedFromJournal, mime, deferToCalls)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Finishing the un-merge of $mergedName threw; the merged call is kept", e)
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(CATALOGUE_STEP), Arg.cls(e)))
            return Outcome.Failed(MergeFailure.CATALOGUE_FAILED_PARTIAL, "The un-merge could not be finished; the merged call is kept, and running it again finishes it")
        }
    }

    /**
     * The document an earlier, dead run published for [part], or null: publish it (D8, F5). A URI line's document is ours: kept when it is
     * whole (staged size, the manifest's frame count, the same bytes), else removed by that URI (`PARTIAL_PART_REMOVED`). A PENDING part's
     * document under its exact name is adopted only when whole; anything else is left alone (it may be the person's) with `ADOPT_REJECTED`.
     */
    private fun earlierCopy(context: Context, run: UnMergeRun.Run, part: MergePartEntry, staged: File, folderDocs: Map<String, Uri>): Uri? {
        val recorded = run.earlierPublished[part.partName]?.let(Uri::parse)
        if (recorded != null) {
            if (isWhole(context, recorded, part, staged)) return recorded
            if (MergeResume.deleteByUri(context, recorded.toString())) {
                CallEndLog.record(context, SafeLine.of(UnMergeLines.PARTIAL_PART_REMOVED))
                run.forgetPart(part.partName)
            } else CallEndLog.record(context, SafeLine.of(UnMergeLines.ADOPT_REJECTED))
            return null
        }
        if (part.partName !in run.earlierPending) return null
        val byName = folderDocs[part.partName] ?: return null
        if (isWhole(context, byName, part, staged)) return byName
        CallEndLog.record(context, SafeLine.of(UnMergeLines.ADOPT_REJECTED))
        return null
    }

    /** Whether [uri] is [part] whole: it reads back at [staged]'s size, holds the manifest's frame count, and holds exactly its bytes. */
    internal fun isWhole(context: Context, uri: Uri, part: MergePartEntry, staged: File): Boolean {
        val stagedSize = staged.length()
        if (stagedSize <= 0L || SafHelper.fileSize(context, uri) != stagedSize) return false
        val frames = runCatching { context.contentResolver.openFileDescriptor(uri, "r")!!.use { MergeFormat.frameCount(it.fileDescriptor) } }.getOrDefault(-1)
        return frames == part.frameCount && PublishedMatch.sameBytes(context, uri, staged)
    }

    /** The run ended in a known, consistent state: its release deletes the journal and withdraws the stuck notice (D3). */
    private fun clearJournal(@Suppress("UNUSED_PARAMETER") context: Context, run: UnMergeRun.Run) {
        run.release = RunClaim.Release.CLEAR
    }

    /** Steps 4-5 of [unMerge]: catalogue the published parts, move the merged call's data onto them, retire the merged call. */
    private suspend fun catalogueAndRetire(
        context: Context,
        run: UnMergeRun.Run,
        db: RecordingDatabase,
        entry: RecordingEntry,
        allParts: List<MergePartEntry>,
        parts: List<MergePartEntry>,
        published: List<Uri>,
        reusedFromJournal: List<MergePartEntry>,
        mime: String,
        deferToCalls: Boolean,
    ): Outcome {
        val mergedName = run.mergedName
        // 4. Catalogue every part before the merged recording may go: until a part has its row it is a hidden part,
        //    and deleting the merged call would take its kept data with it (N2). A row write that fails undoes the
        //    rows and files of this un-merge and keeps the merged call, as a failed publish does.
        val rowFailure = UnMergeRows.catalogueParts(context, parts, published)
        if (rowFailure != null) {
            AppLogger.e(TAG, "Could not catalogue ${rowFailure.part}; undoing this un-merge, $mergedName kept: ${rowFailure.reason}")
            val undone = removePublished(context, published, parts) && rowFailure.rowsUndone
            val position = parts.indexOfFirst { it.partName == rowFailure.part } + 1
            CallEndLog.record(context, SafeLine.of(UnMergeLines.CATALOGUE_FAILED, Arg.count(position), Arg.count(parts.size), Arg.flag(undone)))
            if (undone) clearJournal(context, run)
            return unMergeFailure("A call could not be restored to your library", undone, MergeFailure.CATALOGUE_FAILED, MergeFailure.CATALOGUE_FAILED_PARTIAL)
        }
        parts.forEach { part -> RecordingCatalog.setDuration(context, part.partName, part.durationUs / 1_000_000L) }
        // Each restored part (and one an earlier run catalogued) is sent wherever recordings go AFTER the release (D10): a run never
        // routes a name it holds, since the copy worker would refuse its own run's copy.
        // The merged call's own star, tags, note, transcript, marks and summary are the user's too: they go to the parts BEFORE the
        // merged call is removed (N2-001, BabApps #431). If they cannot, the merged call stays.
        // §12: the carry runs once per un-merge. #carried is written right after it commits; a re-run past it does not carry again.
        val carried = run.carried || UserDataCarrier.carry(
            context,
            from = listOf(CarrySide(mergedName)),
            to = allParts.map { CarrySide(it.partName, it.startTimeUs / 1000, it.durationUs / 1000) },
            plan = CarryPlan.UNMERGE,
            noteHeading = LocalizedContext.of(context).getString(R.string.merge_note_heading),
        )
        if (carried && !run.carried && !run.markCarried()) CallEndLog.record(context, SafeLine.of(UnMergeLines.NOTE_FAILED))
        if (!carried) {
            AppLogger.e(TAG, "Could not carry the merged call's star, tags and note onto its parts; $mergedName kept")
            CallEndLog.record(context, SafeLine.of(UnMergeLines.CARRY_FAILED))
            return Outcome.Failed(MergeFailure.CATALOGUE_FAILED_PARTIAL, "The merged call's star, tags and note could not be moved to its calls, so it was kept")
        }
        return finishRetirement(context, run, db, entry, allParts.size, deferToCalls)
    }

    /**
     * Retires the merged call once every part is catalogued and its data carried: the file and its row (whose delete cascade also drops
     * the manifest), then the merged call's own metadata, and only then the journal. The JOURNAL is what says an un-merge is unfinished:
     * a death or a throw anywhere in here leaves it, and the next app start ([com.baba.callvault.ui.common.UnMergeResume]) clears the
     * leftovers; a death between the row and its manifest is finished by a re-run, which takes the "row already gone" path of [unMergeUnderRun].
     *
     * The merged call's row is read AGAIN here: the snapshot taken when the run began is minutes old, and a Drive copy stamped meanwhile
     * would otherwise be left in the user's Drive with no row. A call that comes up (for the resume) holds the retirement off BEFORE any file
     * goes. A file the folder refused to delete, or a row that stayed after its delete, is told and never reported as "done".
     */
    private suspend fun finishRetirement(
        context: Context, run: UnMergeRun.Run, db: RecordingDatabase, entry: RecordingEntry?, restored: Int, deferToCalls: Boolean,
    ): Outcome {
        val mergedName = run.mergedName
        val holdOff = { deferToCalls && callUp(context) }
        var copiesKept = 0
        try {
            if (holdOff()) return refused(context, Outcome.Refused(MergeFailure.CALL_ACTIVE))
            // The merged file goes now: a playing merged recording is stopped first, never left on a deleted file (BabApps #536).
            PlaybackStopHook.beforeConsuming(context, listOf(mergedName))
            val current = if (entry != null) db.recordingDao().findByName(mergedName) else null
            if (current != null) {
                // Each file is looked at for a call again before it goes; a copy the folder refuses is told, by kind only.
                if (current.localUri?.let { DocumentProbe.stateOf(context, Uri.parse(it)) } == DocState.MISSING) {
                    CallEndLog.record(context, SafeLine.of(UnMergeLines.MERGED_FILE_ALREADY_GONE))
                }
                val kept = MergeRetire.deleteFiles(context, current, holdOff) ?: return refused(context, Outcome.Refused(MergeFailure.CALL_ACTIVE))
                kept.forEach { CallEndLog.record(context, SafeLine.of(UnMergeLines.MERGED_COPY_KEPT, Arg.code(it))) }
                copiesKept = kept.size
                RecordingCatalog.removeName(context, mergedName, CascadeReason.MERGE_RETIRE_AFTER_CARRY)
                // removeName swallows a failed row delete: the row is read back, so "removed" is something seen, not assumed.
                if (db.recordingDao().findByName(mergedName) != null) {
                    CallEndLog.record(context, SafeLine.of(UnMergeLines.ROW_KEPT))
                    return Outcome.Failed(MergeFailure.UNMERGE_UNFINISHED, "The calls are restored but the merged call's row could not be removed; the next start finishes it")
                }
            }
            MergeMetadata.onUnMerge(context, mergedName)
            db.mergePartDao().deleteParts(mergedName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Removing the merged call $mergedName threw; the calls are restored", e)
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(RETIRE_STEP), Arg.cls(e)))
            return Outcome.Failed(MergeFailure.UNMERGE_UNFINISHED, "The calls are restored but removing the merged call did not finish; the next start finishes it")
        }
        clearJournal(context, run)
        AppLogger.i(TAG, "Un-merged $mergedName back into $restored calls")
        CallEndLog.record(context, SafeLine.of(if (copiesKept == 0) UnMergeLines.DONE else UnMergeLines.RETIRED_PARTLY, Arg.count(restored)))
        return Outcome.UnMerged(restored)
    }

    /**
     * The message for a failed un-merge. "Nothing was changed" only when the undo really succeeded; otherwise it
     * says the merged call is kept but a restored copy may be left over, so the user is not told something false.
     */
    private fun unMergeFailure(what: String, undone: Boolean, whole: MergeFailure, partial: MergeFailure): Outcome.Failed =
        if (undone) Outcome.Failed(whole, "$what, so nothing was changed")
        else Outcome.Failed(partial, "$what. The merged call is kept, but a partly restored call may be left in your folder")

    /** Removes the parts published so far; true when every one is gone (each refusal is logged). */
    private fun removePublished(context: Context, published: List<Uri>, parts: List<MergePartEntry>): Boolean {
        var all = true
        published.forEachIndexed { j, done ->
            val removed = try {
                SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, done), parts[j].partName)
            } catch (e: Exception) {
                CallEndLog.record(context, SafeLine.of(UnMergeLines.UNDO_THREW, Arg.cls(e)))
                false
            }
            if (!removed) {
                AppLogger.e(TAG, "Undoing the un-merge: ${parts[j].partName} could not be removed again")
                all = false
            }
        }
        return all
    }

    /**
     * Publishes [staged] as [name] and returns its URI only when the published document reads back at the
     * staged size; otherwise removes whatever was published, logs why, and returns null.
     */
    private fun publishVerified(context: Context, folderUri: Uri, name: String, mime: String, staged: File, thisRun: UnMergeRun.Run): Uri? {
        val stagedSize = staged.length()
        // D8, F1: the hidden staging document and the final URI are journaled by the publish's own callbacks, as they happen.
        val uri = SafHelper.publishStagedRecording(
            context, folderUri, name, mime, staged, com.baba.callvault.system.storage.StagingRegister.Caller.MERGE, durable = false,
            onCreated = { token -> token.stagingUri?.let { thisRun.recordHidden(name, token.publishId, it) } },
            onRenamed = { token -> token.finalUri?.let { thisRun.recordPublished(name, it) } },
        ) ?: run {
            AppLogger.e(TAG, "Publishing $name failed")
            return null
        }
        val size = SafHelper.fileSize(context, uri)
        if (stagedSize > 0L && size == stagedSize) return uri
        AppLogger.e(TAG, "Published $name reads back as $size bytes, staged $stagedSize; removing it")
        SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, uri), name)
        return null
    }

    /** Runs [block] with every source open, closing them all whatever happens. */
    internal fun <T> openAll(context: Context, uris: List<Uri>, block: (List<java.io.FileDescriptor>) -> T): T {
        val opened = mutableListOf<android.os.ParcelFileDescriptor>()
        try {
            uris.forEach { uri ->
                opened += context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("Could not open $uri")
            }
            return block(opened.map { it.fileDescriptor })
        } finally {
            opened.forEach { runCatching { it.close() } }
        }
    }

    /** Reads each input's existing manifest, then hands the arithmetic to [MergeManifest]. */
    internal suspend fun flatten(
        context: Context,
        entries: List<RecordingEntry>,
        boundaries: List<AudioConcat.PartBoundary>,
    ): List<MergePartEntry> {
        val dao = RecordingDatabase.get(context).mergePartDao()
        val inputs = entries.map { entry ->
            MergeManifest.Input(
                displayName = entry.displayName,
                lastModified = entry.lastModified,
                existingParts = dao.partsOf(entry.displayName),
                origin = entry.origin.name,
            )
        }
        return MergeManifest.flatten(inputs, boundaries)
    }

    /**
     * Takes a merged input out of the library once the merged recording holds it: its audio ([MergeRetire.deleteInputFiles]) and its catalog
     * row, but NOT its sidecars, transcript, notes, tags, star, marks, speaker turns or summary, which stay hidden by [HiddenMergeParts] so
     * un-merge gives them back. An input that was itself a merge is different: un-merge returns its originals, never it, so its old manifest
     * is dropped and its own copied data goes with it. A copy the folder refused keeps the row too.
     */
    internal suspend fun retireMergedInput(context: Context, name: String, wasMerge: Boolean): Boolean {
        if (MergeRetire.deleteInputFiles(context, name) == MergeRetire.Retire.Kept) return false
        // Its audio is gone, so a transcription checkpoint of it can never be resumed (G10-C §4.4); its kept transcript is not this.
        com.baba.callvault.transcription.PassCheckpoint.deleteFor(context, listOf(name))
        // [wasMerge] comes from the caller (the live run's read before the join, or the journal's #wasmerge), never from the manifest now:
        // an earlier, dead attempt may already have dropped it, and forgetName would then orphan the input's own copied data (D7, T28).
        if (wasMerge) {
            RecordingDatabase.get(context).mergePartDao().deleteParts(name)
            RecordingCatalog.removeName(context, name, CascadeReason.MERGE_RETIRE_AFTER_CARRY)
            RecordingSidecars.deleteFor(context, listOf(name))
        } else {
            RecordingCatalog.forgetName(context, name)
        }
        return true
    }

    internal fun mimeFor(extension: String) =
        if (extension.equals("ogg", ignoreCase = true)) "audio/ogg" else "audio/mp4"

    internal fun cleanUp(descriptor: android.os.ParcelFileDescriptor, staging: File) {
        runCatching { descriptor.close() }
        staging.delete()
    }
}
