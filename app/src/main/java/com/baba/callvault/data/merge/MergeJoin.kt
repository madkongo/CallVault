/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.merge.MergeService.Outcome
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StagingRegister
import com.baba.callvault.system.storage.UploadLeases
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.ui.common.RunResume
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * The merge (BabApps #582, design D6), moved out of [MergeService]. Every step that changes something is written to the run's journal
 * BEFORE it acts, so a death anywhere leaves a journal the resume can finish or undo ([MergeResume]); until the journal says CATALOGUED the
 * output stays hidden (D17), and no input is touched before that.
 */
internal object MergeJoin {

    /** The step number `THREW` names for a live rollback that threw (the un-merge steps use 1 to 8). */
    private const val ROLLBACK_STEP = 20
    private const val TAG = "CV:Merge"

    /** What the run's `finally` does with its journal, and what it routes after (D10). */
    private class RunState {
        var verdict = RunClaim.Release.UNTOUCHED
        var retired: Set<String> = emptySet()
        var output: String? = null
    }

    suspend fun merge(
        context: Context,
        primaryName: String,
        thenNames: List<String>,
        onPartProgress: (Int) -> Unit,
        onPhase: (MergePhase) -> Unit,
    ): Outcome {
        if (thenNames.isEmpty()) return Outcome.Refused(MergeFailure.NEEDS_TWO)
        // G09-A F2: a merge routes and deletes parts, which wait while the distribution is frozen.
        if (FreezeGate.holds(context, FrozenConsumer.MERGE)) return Outcome.Refused(MergeFailure.FROZEN)
        val names = listOf(primaryName) + thenNames
        if (names.size != names.toSet().size) return Outcome.Refused(MergeFailure.DUPLICATE_PART)
        if (!MergeService.notesSettled(context)) return Outcome.Refused(MergeFailure.BUSY)
        val folderUri = AppPreferences(context).getRecordingFolderUri() ?: return Outcome.Failed(MergeFailure.FOLDER_MISSING)
        // M1. One listing of the folder, made before the lock (provider I/O stays out of it), for the free output name (F11, N6).
        val folderNames = runCatchingSuspend { SafHelper.listFolder(context, folderUri) }.getOrNull()?.entries?.mapTo(HashSet()) { it.name }
        val held = when (val taken = RunClaim.take(context, RunClaim.Request.Merge(names, folderNames))) {
            is RunClaim.Taken.Ok -> taken.held
            is RunClaim.Taken.Refused -> return Outcome.Refused(taken.failure)
            RunClaim.Taken.Gone -> return Outcome.Refused(MergeFailure.BUSY)
        }
        val state = RunState().apply { output = held.key }
        val tempFiles = mutableListOf<File>()
        try {
            // M2. Copies to Drive already running on these calls finish first; only a release ends one (D5, F3).
            if (!UploadLeases.awaitNone(context, names) { onPhase(MergePhase.WAITING_FOR_DRIVE) }) {
                return Outcome.Refused(MergeFailure.DRIVE_COPY_RUNNING)
            }
            RunClaim.activate(held)
            return joinClaimed(context, held, names, folderUri, state, tempFiles, onPartProgress, onPhase)
        } finally {
            // C92: a caller cancelled once the originals started to go still gets its release and its routing (D10), so the merged call
            // is never left unrouted; every suspend call here would otherwise throw at once.
            withContext(NonCancellable) {
                tempFiles.forEach { runCatchingSuspend { it.delete() } }
                val gone = RunClaim.release(context, held, state.verdict)
                // The output is routed only when it has a row (a merge that was undone has none); retired inputs are never routed (D10).
                if (gone) RunRoute.afterRelease(context, held.names, state.retired, listOfNotNull(state.output))
                if (state.verdict == RunClaim.Release.KEEP) RunResume.soon(context, RunJournal.Kind.MERGE, held.key)
            }
        }
    }

    /** M3–M4: fresh rows, downloads, the join and its verification; then [finish]. Called with the claim ACTIVE. */
    private suspend fun joinClaimed(
        context: Context, held: RunClaim.Held, names: List<String>, folderUri: Uri, state: RunState, tempFiles: MutableList<File>,
        onPartProgress: (Int) -> Unit, onPhase: (MergePhase) -> Unit,
    ): Outcome {
        val db = RecordingDatabase.get(context)
        // M3. The rows are read only now, under the claim and after the drain (D5): never a snapshot from before.
        val entries = names.map { name ->
            db.recordingDao().findByName(name) ?: return Outcome.Failed(MergeFailure.NOT_AVAILABLE, "$name is not in the catalog")
        }
        val wasMerge = entries.filter { db.mergePartDao().partsOf(it.displayName).isNotEmpty() }.mapTo(LinkedHashSet()) { it.displayName }
        if (entries.any { it.localUri == null }) onPhase(MergePhase.DOWNLOADING)
        val sources = entries.map { entry ->
            entry.localUri?.let(Uri::parse) ?: run {
                val driveUri = entry.driveUri?.let(Uri::parse)
                    ?: return Outcome.Refused(MergeFailure.NOT_AVAILABLE, "${entry.displayName} is not on the phone or in Drive")
                val temp = MergeService.downloadToCache(context, driveUri, entry.displayName)
                    ?: return Outcome.Failed(MergeFailure.DRIVE_DOWNLOAD_FAILED, "Couldn't download ${entry.displayName} from Drive")
                tempFiles += temp
                Uri.fromFile(temp)
            }
        }
        val primaryName = names.first()
        val mime = MergeService.mimeFor(primaryName.substringAfterLast('.', "m4a"))
        // M4. Join into app-private staging, journaled (JOINING + #staging) before anything is written there.
        onPhase(MergePhase.MERGING)
        val staged = SafHelper.createAudioFile(context, folderUri, primaryName, mime, recoverable = false)
            ?: return Outcome.Failed(MergeFailure.SAVE_FAILED, "Could not open the recordings folder for writing")
        val stagingFile = staged.stagingFile ?: run {
            runCatchingSuspend { staged.descriptor.close() }
            return Outcome.Failed(MergeFailure.SAVE_FAILED, "Expected a staged file to verify before deleting anything")
        }
        if (!write(context, held) { it.copy(step = RunJournal.Step.JOINING, staging = stagingFile.path) }) {
            MergeService.cleanUp(staged.descriptor, stagingFile)
            return Outcome.Failed(MergeFailure.STORAGE)
        }
        val boundaries = try {
            MergeService.openAll(context, sources) { fds -> AudioConcat.concat(fds, staged.descriptor.fileDescriptor, onPartProgress) }
        } catch (e: MergeFormat.Incompatible) {
            MergeService.cleanUp(staged.descriptor, stagingFile)
            return Outcome.Refused(e.failure, e.message ?: e.failure.log)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Joining failed", e)
            MergeService.cleanUp(staged.descriptor, stagingFile)
            return Outcome.Failed(MergeFailure.JOIN_FAILED, e.message ?: MergeFailure.JOIN_FAILED.log)
        }
        runCatchingSuspend { staged.descriptor.close() }
        val expected = boundaries.sumOf { it.frameCount }
        val actual = runCatchingSuspend { FileInputStream(stagingFile).use { MergeFormat.frameCount(it.fd) } }.getOrElse { e ->
            AppLogger.e(TAG, "Could not re-open the merged file to verify it", e)
            stagingFile.delete()
            return Outcome.Failed(MergeFailure.READ_BACK_FAILED)
        }
        if (actual != expected) {
            AppLogger.e(TAG, "Verification failed: expected $expected frames, read $actual. Nothing deleted.")
            stagingFile.delete()
            return Outcome.Failed(MergeFailure.INCOMPLETE, "The merged recording was incomplete, so nothing was changed")
        }
        val manifest = MergeService.flatten(context, entries, boundaries)
        // M5 onward cannot be cancelled half-way (C92): the Activity that started this merge can be rebuilt by a notification tap.
        return withContext(NonCancellable) {
            finish(context, held, Plan(folderUri, mime, stagingFile, boundaries, entries, manifest, wasMerge), state, tempFiles, onPhase)
        }
    }

    private class Plan(
        val folderUri: Uri, val mime: String, val stagingFile: File, val boundaries: List<AudioConcat.PartBoundary>,
        val entries: List<RecordingEntry>, val manifest: List<MergePartEntry>, val wasMerge: Set<String>,
    )

    /** M5–M8: publish and prove, catalogue (still hidden), CATALOGUED, retire. See the class comment for the journal. */
    private suspend fun finish(
        context: Context, held: RunClaim.Held, plan: Plan, state: RunState, tempFiles: MutableList<File>, onPhase: (MergePhase) -> Unit,
    ): Outcome {
        val mergedName = held.key
        val stagedSize = plan.stagingFile.length()
        if (!write(context, held) { it.copy(step = RunJournal.Step.PUBLISHING, expect = stagedSize) }) {
            plan.stagingFile.delete()
            return Outcome.Failed(MergeFailure.STORAGE)
        }
        state.verdict = RunClaim.Release.KEEP // touched from here: only a proven undo clears it
        // M5. Each publish callback is a journal write; one that fails means the publish's result is not used (F1).
        var callbackLost = false
        val published = SafHelper.publishStagedRecording(
            context, plan.folderUri, mergedName, plan.mime, plan.stagingFile, StagingRegister.Caller.MERGE, durable = false,
            mergeInputs = held.journal.namesOf(RunJournal.Role.INPUT),
            onCreated = { token ->
                val ok = token.stagingUri?.let { uri -> writeBlocking(context, held) { it.copy(publishId = token.publishId, hidden = uri) } } ?: true
                if (!ok) callbackLost = true
            },
            onRenamed = { token ->
                val ok = token.finalUri?.let { uri -> writeBlocking(context, held) { it.copy(uri = uri) } } ?: true
                if (!ok) callbackLost = true
            },
        )
        if (published == null || callbackLost) {
            if (callbackLost) CallEndLog.record(context, SafeLine.of(UnMergeLines.MERGE_CALLBACK_NOT_WRITTEN))
            AppLogger.e(TAG, "Publishing the merged recording failed; the originals are kept")
            return undoPublish(context, held, published, state, MergeFailure.SAVE_FAILED)
        }
        // N6: a provider that saved the output under another name ("name (1)") never has it catalogued.
        val finalName = runCatchingSuspend { DocumentFile.fromSingleUri(context, published)?.name }.getOrNull()
        if (finalName != null && finalName != mergedName) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.MERGE_OUTPUT_RENAMED))
            return undoPublish(context, held, published, state, MergeFailure.SAVE_FAILED)
        }
        val size = SafHelper.fileSize(context, published)
        if (stagedSize <= 0L || size != stagedSize) {
            AppLogger.e(TAG, "Published merge reads back as $size bytes, staged $stagedSize; originals kept, published copy removed")
            return undoPublish(context, held, published, state, MergeFailure.SAVE_FAILED)
        }
        // M5'. PUBLISHED. The private staging file is kept until M6' (F9): the rollback's proof when the final URI was lost.
        if (!write(context, held) { it.copy(step = RunJournal.Step.PUBLISHED, uri = it.uri ?: published.toString()) }) {
            return undoPublish(context, held, published, state, MergeFailure.STORAGE)
        }
        // M6. Catalogue the output (hidden from every list until CATALOGUED, D17), its manifest and the inputs' carried data.
        val carried = try {
            catalogue(context, mergedName, published, size, plan)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Cataloguing the merged recording failed; it is undone", e)
            return rollbackLive(context, held, state, MergeFailure.CATALOGUE_FAILED)
        }
        val keepOriginals = AppPreferences(context).isKeepOriginalsAfterMerge()
        val retire = !keepOriginals && carried
        if (!keepOriginals && !carried) AppLogger.w(TAG, "The inputs' data was not carried; the inputs are kept this time")
        // M6'. CATALOGUED (with its folder sync, D1): from here the output is visible and the merge only goes forward.
        if (!write(context, held) { it.copy(step = RunJournal.Step.CATALOGUED, retire = retire, wasMerge = plan.wasMerge) }) {
            return rollbackLive(context, held, state, MergeFailure.STORAGE)
        }
        plan.stagingFile.delete()
        // M7. Only now is anything of the user's removed (D7: by name, fresh row, wasMerge from M3).
        try {
            state.retired = MergeResume.forward(context, RunJournal.find(context.filesDir, RunJournal.Kind.MERGE, mergedName) ?: held.journal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Retiring the originals failed part-way; it is finished in a minute", e)
            return Outcome.Merged(mergedName, plan.manifest.size) // KEEP: RunResume.soon finishes it (D6)
        }
        state.verdict = RunClaim.Release.CLEAR
        // M8. Clean up the downloads as a visible step, then the release (CLEAR) and the routing (D10) in the caller's finally.
        if (tempFiles.isNotEmpty()) {
            onPhase(MergePhase.DELETING_TEMP)
            tempFiles.forEach { runCatchingSuspend { it.delete() } }
            tempFiles.clear()
        }
        onPhase(MergePhase.COMPLETED)
        AppLogger.i(TAG, "Merged ${plan.entries.size} calls (${plan.manifest.size} parts)")
        return Outcome.Merged(mergedName, plan.manifest.size)
    }

    /** M6: the row, its duration, the manifest, the parts' metadata and the merged inputs' own data. True when all data arrived. */
    private suspend fun catalogue(context: Context, mergedName: String, published: Uri, size: Long, plan: Plan): Boolean {
        val db = RecordingDatabase.get(context)
        RecordingCatalog.recordLocal(
            context, mergedName, published, size,
            plan.entries.first().lastModified.takeIf { it > 0 } ?: System.currentTimeMillis(), com.baba.callvault.data.recordings.db.RecordingOrigin.MERGED,
        )
        RecordingCatalog.setDuration(context, mergedName, plan.boundaries.sumOf { it.durationUs } / 1_000_000L)
        val stamped = plan.manifest.map { it.copy(mergedName = mergedName) }
        db.mergePartDao().insertAll(stamped)
        val partsCarried = MergeMetadata.onMerge(context, mergedName, stamped)
        // A merged INPUT has marks of its own its parts never held (star, tags, note, transcript): carried BEFORE it is retired (N2-002).
        val inputsCarried = MergeService.carryMergedInputs(context, db, plan.entries, plan.boundaries, mergedName)
        return partsCarried && inputsCarried
    }

    /** A publish that cannot be used: the documents it made are removed by their URIs; CLEAR when they are gone, else KEEP (D6). */
    private suspend fun undoPublish(context: Context, held: RunClaim.Held, published: Uri?, state: RunState, failure: MergeFailure): Outcome {
        val j = RunJournal.find(context.filesDir, RunJournal.Kind.MERGE, held.key)
        var gone = true
        val hidden = j?.hidden
        if (hidden != null) {
            if (MergeResume.deleteByUri(context, hidden)) {
                j?.publishId?.let { runCatchingSuspend { StagingRegister.of(context).remove(it, durable = false) } }
            } else {
                gone = false
            }
        }
        val doc = j?.uri ?: published?.toString()
        if (doc != null && !MergeResume.deleteByUri(context, doc)) gone = false
        j?.staging?.let { File(it).delete() }
        state.verdict = if (gone && j != null) RunClaim.Release.CLEAR else RunClaim.Release.KEEP
        return Outcome.Failed(failure, "The merged recording could not be saved to your folder")
    }

    /** M6 or M6' failed: the inline rollback (D9); CLEAR when it completed, else KEEP (the resume finishes it). Inputs are untouched. */
    private suspend fun rollbackLive(context: Context, held: RunClaim.Held, state: RunState, failure: MergeFailure): Outcome {
        val j = RunJournal.find(context.filesDir, RunJournal.Kind.MERGE, held.key) ?: held.journal
        // A rollback that throws keeps the journal (KEEP): the resume undoes it within a minute (D6); the throw is told always-on.
        val undo = runCatchingSuspend { MergeResume.rollback(context, j) }
            .onFailure { CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(ROLLBACK_STEP), Arg.cls(it))) }.getOrNull()
        state.verdict = if (undo?.complete == true) RunClaim.Release.CLEAR else RunClaim.Release.KEEP
        undo?.let { CallEndLog.record(context, MergeResume.rolledBackLine(it)) }
        return Outcome.Failed(failure)
    }

    /** One journal write for this run; false when it is not on disk (with its folder sync). */
    private fun write(context: Context, held: RunClaim.Held, change: (RunJournal.Journal) -> RunJournal.Journal): Boolean =
        writeBlocking(context, held, change).also { ok ->
            if (!ok) CallEndLog.record(context, SafeLine.of(UnMergeLines.RUN_JOURNAL_WRITE_FAILED, Arg.count(stepOf(context, held))))
        }

    private fun writeBlocking(context: Context, held: RunClaim.Held, change: (RunJournal.Journal) -> RunJournal.Journal): Boolean = try {
        RunJournal.update(context.filesDir, RunJournal.Kind.MERGE, held.key, change) != null
    } catch (_: IOException) {
        false
    }

    private fun stepOf(context: Context, held: RunClaim.Held): Int =
        runCatching { RunJournal.find(context.filesDir, RunJournal.Kind.MERGE, held.key)?.step?.ordinal }.getOrNull() ?: 0
}
