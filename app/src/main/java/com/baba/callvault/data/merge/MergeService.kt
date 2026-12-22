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
import androidx.room.withTransaction
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.AppCallNames
import com.baba.callvault.data.recordings.FingerprintBackfill
import com.baba.callvault.data.recordings.db.*
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.data.userdata.*
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.*
import com.baba.callvault.system.updates.UpdateCallGate
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import java.io.File
import kotlinx.coroutines.*

enum class MergePhase { DOWNLOADING, MERGING, DELETING_TEMP, COMPLETED, WAITING_FOR_DRIVE }

/** Both operations create new documents. A committed row or a possible final is never rolled back. */
object MergeService {
    sealed interface Outcome {
        data class Merged(val mergedName: String, val partCount: Int) : Outcome { internal var result: MergeOffer? = null }
        data class UnMerged(val restored: Int) : Outcome { internal var result: MergeOffer? = null }
        data class Refused(val failure: MergeFailure, val reason: String = failure.log) : Outcome
        data class Failed(val failure: MergeFailure, val reason: String = failure.log) : Outcome
    }

    internal fun catalogSeconds(partDurationUs: Long?, boundaries: List<AudioConcat.PartBoundary>): Long {
        val us = partDurationUs ?: boundaries.fold(0L) { sum, part -> Math.addExact(sum, part.durationUs) }
        return us / 1_000_000L + if (us % 1_000_000L >= 500_000L) 1L else 0L
    }

    private const val NOTES_BARRIER_MS = 10_000L
    internal suspend fun notesSettled(context: Context): Boolean =
        withTimeoutOrNull(NOTES_BARRIER_MS) { com.baba.callvault.data.UserWrites.barrier(context).await() } != null

    suspend fun merge(context: Context, primaryName: String, thenNames: List<String>,
                      onPartProgress: (Int) -> Unit = {}, onPhase: (MergePhase) -> Unit = {}): Outcome =
        create(context,listOf(primaryName) + thenNames,false,onPhase) { index, _ -> onPartProgress(index) }

    suspend fun unMerge(context: Context, mergedName: String, onPartProgress: (Int,Boolean) -> Unit = { _, _ -> }): Outcome =
        create(context,listOf(mergedName),true,{},onPartProgress)

    private suspend fun create(c: Context, names: List<String>, split: Boolean, phase: (MergePhase) -> Unit,
                               progress: (Int,Boolean) -> Unit): Outcome = withContext(Dispatchers.IO) {
        try {
            if (FreezeGate.holds(c,FrozenConsumer.MERGE)) throw MergeIO.Refusal(MergeFailure.FROZEN)
            if (!split && names.size < 2) throw MergeIO.Refusal(MergeFailure.NEEDS_TWO)
            if (names.distinct().size != names.size) throw MergeIO.Refusal(MergeFailure.DUPLICATE_PART)
            MergeIO.checkCall(c)
            if (!notesSettled(c)) throw MergeIO.Refusal(MergeFailure.BUSY)
            val folder = AppPreferences(c).getRecordingFolderUri() ?: throw MergeIO.Refusal(MergeFailure.FOLDER_MISSING)
            val result = DocumentProbe.bounded(c,folder.authority.orEmpty()) { SafHelper.listFolder(c,folder) }
            val listing = (result as? DocumentProbe.Bounded.Value)?.value ?: throw MergeIO.Refusal(MergeFailure.FOLDER_MISSING)
            val occupied = listing.entries.mapTo(hashSetOf()) { it.name }
            val request = if (split) RunClaim.Request.UnMerge(names.single(),occupied) else RunClaim.Request.Merge(names,occupied)
            val held = when (val taken = RunClaim.take(c,request)) {
                is RunClaim.Taken.Ok -> taken.held
                is RunClaim.Taken.Refused -> throw MergeIO.Refusal(taken.failure)
            }
            val run = Creation(c,held,folder,split)
            val outcome = try { run.execute(phase,progress) } finally {
                RunClaim.release(held)
                if (run.created.isNotEmpty() && isActive && UpdateCallGate.callFree(c,"routing recordings"))
                    RunRoute.afterRelease(c,held.names,emptySet(),run.created)
            }
            val kind = if (split) RunJournal.Kind.UNMERGE else RunJournal.Kind.MERGE
            CallEndLog.record(c,SafeLine.of(UnMergeLines.CREATED,Arg.code(kind),Arg.count(run.created.size)))
            outcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = when (e) {
                is MergeIO.Refusal -> e.why
                is MergeFormat.Incompatible -> e.failure
                is ArithmeticException -> MergeFailure.INCOMPLETE
                is FailedAt -> e.reason
                else -> MergeFailure.NOT_AVAILABLE
            }
            val refused = e is MergeIO.Refusal || e is MergeFormat.Incompatible || e is ArithmeticException
            CallEndLog.record(c,SafeLine.of(if (refused) UnMergeLines.REFUSED else UnMergeLines.CREATE_FAILED,Arg.code(failure)))
            if (refused) Outcome.Refused(failure) else Outcome.Failed(failure)
        }
    }

    private class FailedAt(val reason: MergeFailure, cause: Exception) : Exception(cause)

    private class Creation(val c: Context, val held: RunClaim.Held, val folder: Uri, val split: Boolean) {
        private val proofs = mutableListOf<OutputProof>()
        val created = mutableListOf<String>()
        private val db get() = RecordingDatabase.get(c)

        private suspend fun checkReady() {
            currentCoroutineContext().ensureActive()
            MergeIO.checkCall(c)
            if (FreezeGate.holds(c,FrozenConsumer.MERGE)) throw MergeIO.Refusal(MergeFailure.FROZEN)
            if (AppPreferences(c).getRecordingFolderUri() != folder) throw MergeIO.Refusal(MergeFailure.FOLDER_MISSING)
        }

        suspend fun execute(phase: (MergePhase) -> Unit, progress: (Int,Boolean) -> Unit): Outcome {
            if (!UploadLeases.awaitNone(c,held.names) { phase(MergePhase.WAITING_FOR_DRIVE) })
                throw MergeIO.Refusal(MergeFailure.DRIVE_COPY_RUNNING)
            CallBusy.activate(held.claim)
            checkReady()
            held.sources.forEachIndexed { i, source ->
                val row = db.recordingDao().findByName(source.displayName)
                if (row == null || row.localUri != source.localUri || row.lastModified != source.lastModified ||
                    row.origin != source.origin || row.localSizeBytes != source.localSizeBytes ||
                    (source.localUri == null && row.driveUri != source.driveUri) ||
                    db.mergePartDao().partsOf(source.displayName) != held.parts[i])
                    throw MergeIO.Refusal(MergeFailure.NOT_AVAILABLE)
            }
            if (held.sources.any { it.localUri == null }) phase(MergePhase.DOWNLOADING)
            else phase(MergePhase.MERGING)
            val dir = MergeScratch.begin(c)
            try {
                val prepared = MergeIO.prepare(c,held,split,dir)
                held.targets.forEachIndexed { i, name ->
                    checkReady()
                    progress(i,false)
                    val entry = at(MergeFailure.SAVE_FAILED) { publish(prepared,i,name) }
                    at(MergeFailure.CATALOGUE_FAILED) { insert(entry.first,prepared,entry.second) }
                    if (split) progress(i,true)
                }
                at(MergeFailure.DETAILS) { carry(prepared) }
                // Creation is complete. Keep the success message, but never enable a move
                // when optional cleanup could not establish and clear every duplicate.
                val digests = if (clearDownloads(prepared)) prepared.inputs.map { it.digest } else emptyList()
                val result = MergeOffer(split, held.sources, held.targets.size, proofs.toList(), digests)
                return if (split) Outcome.UnMerged(created.size).also { it.result = result }
                else Outcome.Merged(held.key,prepared.manifest.size).also { it.result = result }
            } finally { MergeScratch.end(c,dir) }
        }

        // Only the claim owner can clear a closed duplicate. A late probe has no delete callback.
        private suspend fun clearDownloads(prepared: MergeIO.Prepared): Boolean = try {
            prepared.inputs.withIndex().all { (i, input) ->
                val file = input.download ?: return@all true
                val digest = input.digest ?: return@all false
                val source = held.sources[i]
                val remote = source.driveUri ?: return@all false
                checkReady()
                val row = db.recordingDao().findByName(source.displayName)
                if (row?.driveUri != remote || row.driveSizeBytes != source.driveSizeBytes ||
                    row.lastModified != source.lastModified) return@all false
                if (!MergeIO.duplicate(c,file,Uri.parse(remote),digest)) return@all false
                checkReady()
                if (!file.delete()) throw java.io.IOException("download cleanup failed")
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: MergeIO.Refusal) {
            CallEndLog.record(c,SafeLine.of(UnMergeLines.SCRATCH_LEFT,Arg.code(e.why)))
            false
        } catch (e: Exception) {
            CallEndLog.record(c,SafeLine.of(UnMergeLines.THREW,Arg.count(7),Arg.cls(e)))
            false
        }

        private suspend fun <T> at(reason: MergeFailure, block: suspend () -> T): T = try {
            checkReady()
            block()
        } catch (e: CancellationException) { throw e }
          catch (e: MergeIO.Refusal) { throw e }
          catch (e: Exception) { throw FailedAt(reason,e) }

        private suspend fun publish(prepared: MergeIO.Prepared, i: Int, name: String): Pair<RecordingEntry, ByteArray> {
            val file = prepared.files[i]
            val job = currentCoroutineContext().job
            val uri = requireNotNull(SafHelper.publishStagedRecording(c,folder,name,mimeFor(name.substringAfterLast('.')),
                file,StagingRegister.Caller.MERGE,durable=false,mergeInputs=held.sources.map { it.displayName },
                shouldStop={ !job.isActive || !UpdateCallGate.callFree(c,"publishing recordings") }))
            // #560 D10: once published (review L3), an app call's mark goes to the output: a merge's from its first input, an unmerge's
            // from that part's leaf.
            AppCallNames.copy(if (split) held.parts.single()[i].partName else held.sources.first().displayName, name)
            checkReady()
            val (bytes, digest) = MergeIO.confirm(c,file,uri,name)
            val part = if (split) prepared.manifest[i] else null
            val entry = RecordingEntry(
                name, localUri = uri.toString(), localSizeBytes = bytes,
                origin = if (!split) RecordingOrigin.MERGED
                    else part?.originalOrigin?.let { RecordingOrigin.valueOf(it) } ?: RecordingOrigin.LEGACY,
                lastModified = part?.originalLastModified ?: held.sources.first().lastModified,
                durationSeconds = catalogSeconds(part?.durationUs, prepared.boundaries),
            )
            checkReady()
            if (!file.delete()) MergeScratch.left(c)
            return entry to digest
        }

        private suspend fun insert(row: RecordingEntry, prepared: MergeIO.Prepared, digest: ByteArray) {
            val id = db.withTransaction {
                val inserted = db.recordingDao().insertSeed(listOf(row)).single()
                check(inserted != -1L)
                if (!split) {
                    check(db.mergePartDao().partsOf(row.displayName).isEmpty())
                    db.mergePartDao().insertAll(prepared.manifest)
                }
                inserted
            }
            proofs.add(OutputProof(id, row, digest))
            created.add(row.displayName)
            try { FingerprintBackfill.schedule(c) } catch (e: Exception) {
                CallEndLog.record(c,SafeLine.of(UnMergeLines.THREW,Arg.count(4),Arg.cls(e)))
            }
        }

        private suspend fun carry(prepared: MergeIO.Prepared) {
            if (split) {
                val targets = prepared.manifest.mapIndexed { i,p -> CarrySide(created[i],p.startTimeUs/1000,p.durationUs/1000) }
                check(UserDataCarrier.carry(c,listOf(CarrySide(held.sources.single().displayName)),targets,CarryPlan.UNMERGE,
                    LocalizedContext.of(c).getString(R.string.merge_note_heading)))
            } else {
                check(MergeMetadata.onMerge(c,held.key,prepared.manifest))
                checkReady()
                check(carryMergedInputs(c,db,held.sources,prepared.boundaries,held.key))
            }
        }
    }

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

    internal fun mimeFor(extension: String) = if (extension.equals("ogg",true)) "audio/ogg" else "audio/mp4"
}
