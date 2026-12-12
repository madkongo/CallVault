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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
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
enum class MergePhase { DOWNLOADING, MERGING, DELETING_TEMP, COMPLETED }

object MergeService {

    private const val TAG = "CV:Merge"

    /** Which part of an un-merge threw, for the always-on line: the publish loop, or the catalogue-and-retire part after it. */
    private const val PUBLISH_STEP = 3
    private const val RETIRE_STEP = 4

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
    private suspend fun notesSettled(context: Context): Boolean =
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
    ): Outcome {
        if (thenNames.isEmpty()) return Outcome.Refused(MergeFailure.NEEDS_TWO)
        // G09-A F2: a merge routes and deletes parts, which wait while the distribution is frozen.
        if (FreezeGate.holds(context, FrozenConsumer.MERGE)) return Outcome.Refused(MergeFailure.FROZEN)

        val names = listOf(primaryName) + thenNames
        if (names.size != names.toSet().size) return Outcome.Refused(MergeFailure.DUPLICATE_PART)
        if (!notesSettled(context)) return Outcome.Refused(MergeFailure.BUSY)

        val db = RecordingDatabase.get(context)
        val entries = names.map { name ->
            db.recordingDao().findByName(name) ?: return Outcome.Failed(MergeFailure.NOT_AVAILABLE, "$name is not in the catalog")
        }

        // Temp copies of any Drive-only parts, pulled down so the frame-copy join (which reads local
        // file descriptors) can see them. Always cleaned up — on success as a visible step, on any
        // failure in the finally below — so a merge never leaves downloads in the cache.
        val tempFiles = mutableListOf<File>()
        try {
            // 0. Resolve each part to a local source. A Drive-only part is downloaded to a temp cache
            //    file first; this is what lets a DRIVE-storage user merge at all (their local copies
            //    were deleted after upload). The download phase is announced only when one is needed.
            if (entries.any { it.localUri == null }) onPhase(MergePhase.DOWNLOADING)
            val sources = entries.map { entry ->
                entry.localUri?.let(Uri::parse) ?: run {
                    val driveUri = entry.driveUri?.let(Uri::parse)
                        ?: return Outcome.Refused(MergeFailure.NOT_AVAILABLE, "${entry.displayName} is not on the phone or in Drive")
                    val temp = downloadToCache(context, driveUri, entry.displayName)
                        ?: return Outcome.Failed(MergeFailure.DRIVE_DOWNLOAD_FAILED, "Couldn't download ${entry.displayName} from Drive")
                    tempFiles += temp
                    Uri.fromFile(temp)
                }
            }

            val folderUri = AppPreferences(context).getRecordingFolderUri()
                ?: return Outcome.Failed(MergeFailure.FOLDER_MISSING)
            val extension = primaryName.substringAfterLast('.', "m4a")
            val mime = mimeFor(extension)

            // 1. Join into app-private staging. Nothing of the user's is touched yet.
            onPhase(MergePhase.MERGING)
            val staged = SafHelper.createAudioFile(context, folderUri, primaryName, mime, recoverable = false)
                ?: return Outcome.Failed(MergeFailure.SAVE_FAILED, "Could not open the recordings folder for writing")
            val stagingFile = staged.stagingFile
                ?: run {
                    runCatching { staged.descriptor.close() }
                    return Outcome.Failed(MergeFailure.SAVE_FAILED, "Expected a staged file to verify before deleting anything")
                }

            val boundaries = try {
                openAll(context, sources) { fds ->
                    AudioConcat.concat(fds, staged.descriptor.fileDescriptor, onPartProgress)
                }
            } catch (e: MergeFormat.Incompatible) {
                cleanUp(staged.descriptor, stagingFile)
                return Outcome.Refused(e.failure, e.message ?: e.failure.log)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Joining failed", e)
                cleanUp(staged.descriptor, stagingFile)
                return Outcome.Failed(MergeFailure.JOIN_FAILED, e.message ?: MergeFailure.JOIN_FAILED.log)
            }
            runCatching { staged.descriptor.close() }

            // 2. VERIFY the staged file before anything is deleted.
            val expected = boundaries.sumOf { it.frameCount }
            val actual = runCatching {
                FileInputStream(stagingFile).use { MergeFormat.frameCount(it.fd) }
            }.getOrElse { e ->
                AppLogger.e(TAG, "Could not re-open the merged file to verify it", e)
                stagingFile.delete()
                return Outcome.Failed(MergeFailure.READ_BACK_FAILED)
            }
            if (actual != expected) {
                AppLogger.e(TAG, "Verification failed: expected $expected frames, read $actual. Nothing deleted.")
                stagingFile.delete()
                return Outcome.Failed(MergeFailure.INCOMPLETE, "The merged recording was incomplete, so nothing was changed")
            }

            // 3. Flatten the manifest. A part that was itself merged contributes its own parts, never
            //    itself, so un-merge is always one level and partName always names an original call.
            val manifest = flatten(context, entries, boundaries)

            // Steps 4-7 cannot be cancelled half-way (C92): the Activity that started this merge can be rebuilt by
            // a notification tap, and a cancel after the originals started to go would leave parts deleted but not
            // retired, or the merged call never sent to Drive. Everything before this point is still cancellable and
            // has touched nothing of the user's.
            return withContext(NonCancellable) {
                finish(context, db, primaryName, names, folderUri, mime, stagingFile, boundaries, entries, manifest, actual, tempFiles, onPhase)
            }
        } finally {
            // Anything still here means we left on an error path — never keep orphaned downloads.
            tempFiles.forEach { runCatching { it.delete() } }
        }
    }

    /** Steps 4-7 of [merge]: publish and prove the merged file, catalogue it, then retire the originals. */
    private suspend fun finish(
        context: Context,
        db: RecordingDatabase,
        primaryName: String,
        names: List<String>,
        folderUri: Uri,
        mime: String,
        stagingFile: File,
        boundaries: List<AudioConcat.PartBoundary>,
        entries: List<RecordingEntry>,
        manifest: List<MergePartEntry>,
        actual: Int,
        tempFiles: MutableList<File>,
        onPhase: (MergePhase) -> Unit,
    ): Outcome {
        // 4. Publish into the user's folder and PROVE it is there before anything of theirs goes: the
        //    published document must read back at exactly the staged size. Until then the originals
        //    are untouched, so a failed or short publish costs nothing but this merge (review C4).
        val mergedName = freeName(context, primaryName)
        val stagedSize = stagingFile.length()
        val published = SafHelper.publishStagedRecording(
            context, folderUri, mergedName, mime, stagingFile, com.baba.callvault.system.storage.StagingRegister.Caller.MERGE, durable = false, mergeInputs = names,
        ) // G16 r4: in the staging register with its inputs; a merge never adopts and has no resume
        if (published == null) {
            AppLogger.e(TAG, "Publishing $mergedName failed; the originals are kept and the staged merge discarded")
            stagingFile.delete()
            return Outcome.Failed(MergeFailure.SAVE_FAILED, "The merged recording could not be saved to your folder")
        }
        val size = SafHelper.fileSize(context, published)
        if (stagedSize <= 0L || size != stagedSize) {
            AppLogger.e(TAG, "Published $mergedName reads back as $size bytes, staged $stagedSize; originals kept, published copy removed")
            SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, published), mergedName)
            stagingFile.delete()
            return Outcome.Failed(MergeFailure.SAVE_FAILED, "The merged recording could not be saved to your folder")
        }
        stagingFile.delete()

        // 5. Catalog the merged recording with its manifest and metadata, still before any delete:
        //    the metadata is copied from the parts, so it has to be read while they exist.
        RecordingCatalog.recordLocal(
            context, mergedName, published, size,
            entries.first().lastModified.takeIf { it > 0 } ?: System.currentTimeMillis(), com.baba.callvault.data.recordings.db.RecordingOrigin.MERGED,
        )
        RecordingCatalog.setDuration(context, mergedName, boundaries.sumOf { it.durationUs } / 1_000_000L)
        val stamped = manifest.map { it.copy(mergedName = mergedName) }
        db.mergePartDao().insertAll(stamped)
        val partsCarried = MergeMetadata.onMerge(context, mergedName, stamped)
        // A merged INPUT (a call that was itself a merge) has marks of its own that its original parts never held: the
        // star, tags and note the user put on it, and a transcript made of the merged file. Carry them BEFORE it is retired
        // (N2-002, BabApps #431); if that fails the inputs are kept, never retired over data that did not arrive.
        val inputsCarried = carryMergedInputs(context, db, entries, boundaries, mergedName)

        // 6. Only now is it safe to remove what the user had. removeEverywhere drops both the local
        //    and the Drive copy of each consumed part — a Drive-only part's Drive original is
        //    replaced by the merged file, same as a local merge replaces the local originals.
        val keepOriginals = AppPreferences(context).isKeepOriginalsAfterMerge()
        if (!keepOriginals && inputsCarried && partsCarried) {
            // Only here are files really consumed: a refused, failed or keep-originals merge never cuts a playing recording (BabApps #536).
            PlaybackStopHook.beforeConsuming(context, entries.map { it.displayName })
            entries.forEach { retireMergedInput(context, it) }
        }
        else if (!keepOriginals) AppLogger.w(TAG, "The inputs' data was not carried; the inputs are kept this time")

        // Same reason as on the way back: the merged recording is a new file, and the parts' Drive
        // copies were just deleted, so without this a library kept in Drive loses the conversation.
        StorageRouter.route(context, published, mergedName, mime)

        // 7. The merge is done; clean up the downloads as a visible step before reporting success.
        if (tempFiles.isNotEmpty()) {
            onPhase(MergePhase.DELETING_TEMP)
            tempFiles.forEach { runCatching { it.delete() } }
            tempFiles.clear()
        }
        onPhase(MergePhase.COMPLETED)

        AppLogger.i(TAG, "Merged ${names.size} calls into $mergedName (${manifest.size} parts, $actual frames)")
        return Outcome.Merged(mergedName, manifest.size)
    }

    /** Carries each merged input's own user data onto [mergedName]. True when there was nothing to carry or it all arrived. */
    private suspend fun carryMergedInputs(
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
    private fun downloadToCache(context: Context, driveUri: Uri, displayName: String): File? = runCatching {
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
     * Outlives its screen the way [merge] does (BabApps #582): cutting touches nothing of the user's and may be stopped,
     * but from the first publish to the last catalogue row the work runs under [NonCancellable], so a cancelled caller
     * can never leave restored parts beside the merged call. Each run cuts into its own folder ([UnMergeRun]), only one
     * run per merged call exists, and a run that died is run again without a second copy of a part it had published.
     */
    suspend fun unMerge(
        context: Context,
        mergedName: String,
        /** (index, finished) as each part is cut and then restored, for the progress list. */
        onPartProgress: (Int, Boolean) -> Unit = { _, _ -> },
    ): Outcome {
        val thisRun = UnMergeRun.begin(context.filesDir, mergedName)
        if (thisRun == null) {
            CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_BUSY))
            return Outcome.Refused(MergeFailure.BUSY)
        }
        try {
            if (thisRun.sweptFolders > 0) CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_SWEPT, Arg.count(thisRun.sweptFolders)))
            return unMergeUnderRun(context, thisRun, onPartProgress)
        } finally {
            UnMergeRun.end(thisRun)
        }
    }

    private suspend fun unMergeUnderRun(context: Context, run: UnMergeRun.Run, onPartProgress: (Int, Boolean) -> Unit): Outcome {
        val mergedName = run.mergedName
        val db = RecordingDatabase.get(context)
        val allParts = db.mergePartDao().partsOf(mergedName)
        if (allParts.isEmpty()) return Outcome.Refused(MergeFailure.NOT_A_MERGE)
        if (!notesSettled(context)) return Outcome.Refused(MergeFailure.BUSY)

        val entry = db.recordingDao().findByName(mergedName)
            ?: return Outcome.Failed(MergeFailure.NOT_AVAILABLE, "$mergedName is not in the catalog")
        val source = entry.localUri?.let(Uri::parse)
            ?: return Outcome.Refused(MergeFailure.MERGED_NOT_ON_PHONE)
        val folderUri = AppPreferences(context).getRecordingFolderUri()
            ?: return Outcome.Failed(MergeFailure.FOLDER_MISSING)

        // 0. A part whose original is still here (merged with "keep originals") is not restored again: publishing
        //    it would create a "name (1)" duplicate and re-point the original's row at it (C62). Only a part whose
        //    original opens and holds exactly the frames the merge took from it is reused; any doubt restores it.
        val reusedIndexes = allParts.indices.filter { originalStillMatches(context, allParts[it]) }.toSet()
        val parts = allParts.filterIndexed { i, _ -> i !in reusedIndexes }
        val indexInAll = allParts.indices.filter { it !in reusedIndexes }
        if (reusedIndexes.isNotEmpty()) {
            AppLogger.i(TAG, "Un-merging $mergedName: ${reusedIndexes.size} original(s) still present are kept, ${parts.size} restored")
            reusedIndexes.forEach { onPartProgress(it, true) }
        }

        // 1. Cut into this run's own staging folder, so a failure leaves the merged recording untouched. filesDir,
        //    not cacheDir: Android may clear a cache under storage pressure, mid-publish.
        val targets = parts.map { File(run.folder, it.partName) }
        val cuts = parts.map { AudioSplit.Cut(it.frameStart, it.frameCount, it.encoderDelayUs, it.encoderPaddingUs) }
        var splitFailure: Throwable? = null
        runCatching {
            context.contentResolver.openFileDescriptor(source, "r")!!.use { pfd ->
                val outs = targets.map { java.io.RandomAccessFile(it, "rw").apply { setLength(0) } }
                try {
                    if (parts.isNotEmpty()) AudioSplit.split(pfd.fileDescriptor, cuts, outs.map { it.fd }) { onPartProgress(indexInAll[it], false) }
                } finally {
                    outs.forEach { runCatching { it.close() } }
                }
            }
        }.onFailure { splitFailure = it }
        splitFailure?.let {
            AppLogger.e(TAG, "Splitting failed; the merged recording is untouched", it)
            CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_SPLIT_FAILED, Arg.cls(it)))
            return Outcome.Failed(MergeFailure.UNMERGE_FAILED)
        }

        // 2. VERIFY every part before removing the merged file.
        parts.forEachIndexed { i, part ->
            val frames = runCatching { FileInputStream(targets[i]).use { MergeFormat.frameCount(it.fd) } }.getOrDefault(-1)
            if (frames != part.frameCount) {
                AppLogger.e(TAG, "${part.partName}: expected ${part.frameCount} frames, got $frames. Nothing deleted.")
                CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_PART_INCOMPLETE))
                return Outcome.Failed(MergeFailure.UNMERGE_PART_INCOMPLETE)
            }
        }

        // Everything above touched nothing of the user's, so a screen that went away may still stop here. Past this line it may not.
        if (!currentCoroutineContext().isActive) CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_STOPPED_EARLY))
        currentCoroutineContext().ensureActive()

        // Steps 3-5 cannot be cancelled half-way, for the reason merge's steps 4-7 cannot (C92): a cancel after the first part
        // is published would leave restored parts beside the merged call, some catalogued and some not, and tell nobody.
        return withContext(NonCancellable) {
            publishAndRetire(context, run, db, entry, allParts, parts, reusedIndexes, indexInAll, targets, folderUri, onPartProgress)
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
    ): Outcome {
        val mergedName = run.mergedName
        // 3. Publish every part and read each back at its staged size, while the merged recording is
        //    still there. Any part that does not make it undoes the ones that did, and the merged call,
        //    its manifest and its metadata stay exactly as they were (review C6).
        val mime = mimeFor(mergedName.substringAfterLast('.', "m4a"))
        val published = mutableListOf<Uri>()
        var reusedFromEarlierRun = 0
        try {
            parts.forEachIndexed { i, part ->
                val earlier = earlierCopy(context, run, part.partName, targets[i])
                val uri = earlier ?: publishVerified(context, folderUri, part.partName, mime, targets[i])
                if (uri == null) {
                    AppLogger.e(TAG, "Could not restore ${part.partName}; undoing ${published.size} restored part(s), $mergedName kept")
                    val undone = removePublished(context, published, parts)
                    CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_PUBLISH_FAILED, Arg.count(i + 1), Arg.count(parts.size), Arg.flag(undone)))
                    if (undone) run.clearJournal()
                    return unMergeFailure("A call could not be restored to your folder", undone, MergeFailure.RESTORE_FAILED, MergeFailure.RESTORE_FAILED_PARTIAL)
                }
                if (earlier != null) reusedFromEarlierRun++ else run.recordPublished(part.partName, uri.toString())
                published += uri
                onPartProgress(indexInAll[i], true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val undone = removePublished(context, published, parts)
            AppLogger.e(TAG, "Restoring a part threw; undoing ${published.size} restored part(s), $mergedName kept", e)
            CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_THREW, Arg.count(PUBLISH_STEP), Arg.cls(e)))
            if (undone) run.clearJournal()
            return unMergeFailure("A call could not be restored to your folder", undone, MergeFailure.RESTORE_FAILED, MergeFailure.RESTORE_FAILED_PARTIAL)
        }
        val reusedFromJournal = reusedIndexes.map { allParts[it] }.filter { it.partName in run.earlierPublished }
        if (reusedFromEarlierRun + reusedFromJournal.size > 0) {
            CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_RESUMED, Arg.count(reusedFromEarlierRun + reusedFromJournal.size)))
        }

        // From here the parts are in the user's folder. Nothing below undoes a file: a throw keeps the merged call and says so,
        // and running the un-merge again reuses what is catalogued and in the folder instead of publishing it twice.
        try {
            return catalogueAndRetire(context, run, db, entry, allParts, parts, published, reusedFromJournal, mime)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Finishing the un-merge of $mergedName threw; the merged call is kept", e)
            CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_THREW, Arg.count(RETIRE_STEP), Arg.cls(e)))
            return Outcome.Failed(MergeFailure.CATALOGUE_FAILED_PARTIAL, "The un-merge could not be finished; the merged call is kept, and running it again finishes it")
        }
    }

    /** The document an earlier, dead run published for [partName], when it still reads back at [staged]'s size; null means publish it. */
    private fun earlierCopy(context: Context, run: UnMergeRun.Run, partName: String, staged: File): Uri? {
        val uri = run.earlierPublished[partName]?.let(Uri::parse) ?: return null
        val stagedSize = staged.length()
        return uri.takeIf { stagedSize > 0L && SafHelper.fileSize(context, it) == stagedSize }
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
    ): Outcome {
        val mergedName = run.mergedName
        // 4. Catalogue every part before the merged recording may go: until a part has its row it is a hidden part,
        //    and deleting the merged call would take its kept data with it (N2). A row write that fails undoes the
        //    rows and files of this un-merge and keeps the merged call, as a failed publish does.
        val rowFailure = catalogueParts(context, parts, published)
        if (rowFailure != null) {
            AppLogger.e(TAG, "Could not catalogue ${rowFailure.part}; undoing this un-merge, $mergedName kept: ${rowFailure.reason}")
            val undone = removePublished(context, published, parts) && rowFailure.rowsUndone
            val position = parts.indexOfFirst { it.partName == rowFailure.part } + 1
            CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_CATALOGUE_FAILED, Arg.count(position), Arg.count(parts.size), Arg.flag(undone)))
            if (undone) run.clearJournal()
            return unMergeFailure("A call could not be restored to your library", undone, MergeFailure.CATALOGUE_FAILED, MergeFailure.CATALOGUE_FAILED_PARTIAL)
        }
        parts.forEachIndexed { i, part ->
            val uri = published[i]
            RecordingCatalog.setDuration(context, part.partName, part.durationUs / 1_000_000L)
            // A restored call is a new file, so it needs sending wherever recordings go — otherwise
            // a part that lived in Drive before the merge comes back device-only, and the copy the
            // user actually relies on is silently missing. Routed rather than copied directly, so it
            // follows the current target and schedule instead of replaying an old state.
            StorageRouter.route(context, uri, part.partName, mime)
        }
        // A part an earlier, dead run published and catalogued is not in [parts] now, but its send may be the step that run died before.
        reusedFromJournal.forEach { part ->
            db.recordingDao().findByName(part.partName)?.localUri?.let { StorageRouter.route(context, Uri.parse(it), part.partName, mime) }
        }
        // The merged call's own star, tags, note, transcript, marks and summary are the user's too: they go to the parts BEFORE the
        // merged call is removed (N2-001, BabApps #431). If they cannot, the merged call stays.
        val carried = UserDataCarrier.carry(
            context,
            from = listOf(CarrySide(mergedName)),
            to = allParts.map { CarrySide(it.partName, it.startTimeUs / 1000, it.durationUs / 1000) },
            plan = CarryPlan.UNMERGE,
            noteHeading = LocalizedContext.of(context).getString(R.string.merge_note_heading),
        )
        if (!carried) {
            AppLogger.e(TAG, "Could not carry the merged call's star, tags and note onto its parts; $mergedName kept")
            CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_CARRY_FAILED))
            return Outcome.Failed(MergeFailure.CATALOGUE_FAILED_PARTIAL, "The merged call's star, tags and note could not be moved to its calls, so it was kept")
        }
        // The merged file goes now: a playing merged recording is stopped first, never left on a deleted file (BabApps #536).
        PlaybackStopHook.beforeConsuming(context, listOf(mergedName))
        removeEverywhere(context, entry)
        db.mergePartDao().deleteParts(mergedName)
        MergeMetadata.onUnMerge(context, mergedName)
        run.clearJournal()

        AppLogger.i(TAG, "Un-merged $mergedName back into ${allParts.size} calls")
        CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_DONE, Arg.count(allParts.size)))
        return Outcome.UnMerged(allParts.size)
    }

    /**
     * True when [part]'s original is still catalogued on the phone, opens, and has exactly the frames the merge
     * took from it, so un-merge can leave it be. Any failure to prove that returns false (the part is restored).
     */
    private suspend fun originalStillMatches(context: Context, part: MergePartEntry): Boolean {
        val row = runCatching { RecordingDatabase.get(context).recordingDao().findByName(part.partName) }.getOrNull()
        val uri = row?.localUri?.let(Uri::parse) ?: return false
        val frames = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { MergeFormat.frameCount(it.fileDescriptor) }
        }.getOrNull()
        return frames != null && frames == part.frameCount
    }

    /** Why [catalogueParts] stopped, and whether it managed to put every row it had changed back. */
    private data class RowFailure(val part: String, val reason: String, val rowsUndone: Boolean)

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
            if (!SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, done), parts[j].partName)) {
                AppLogger.e(TAG, "Undoing the un-merge: ${parts[j].partName} could not be removed again")
                all = false
            }
        }
        return all
    }

    /**
     * Writes each part's catalog row for its [published] copy. On the first failure, puts back every row it had
     * changed (a part catalogued before keeps its earlier row; a hidden part loses only its new row, never its kept
     * data) and returns why; null when every row was written.
     */
    private suspend fun catalogueParts(
        context: Context,
        parts: List<MergePartEntry>,
        published: List<Uri>,
    ): RowFailure? {
        val dao = RecordingDatabase.get(context).recordingDao()
        val before = mutableListOf<Pair<String, RecordingEntry?>>()
        for ((i, part) in parts.withIndex()) {
            val previous = runCatching { dao.findByName(part.partName) }.getOrElse { e ->
                return RowFailure(part.partName, e.message ?: e.javaClass.simpleName, undoRows(context, before))
            }
            before += part.partName to previous
            val uri = published[i]
            val failure = RecordingCatalog.recordLocalReporting(
                context, part.partName, uri, SafHelper.fileSize(context, uri), part.originalLastModified, com.baba.callvault.data.recordings.db.RecordingOrigin.MERGED,
            )
            if (failure != null) {
                return RowFailure(part.partName, failure.message ?: failure.javaClass.simpleName, undoRows(context, before))
            }
        }
        return null
    }

    /**
     * Puts the rows [catalogueParts] changed back as they were, without touching any part's kept data. True when
     * every one was put back.
     */
    private suspend fun undoRows(context: Context, before: List<Pair<String, RecordingEntry?>>): Boolean {
        val dao = RecordingDatabase.get(context).recordingDao()
        var all = true
        before.forEach { (name, previous) ->
            runCatching {
                if (previous != null) dao.upsert(previous)
                else dao.deleteByName(name) // forgetName's own write, but one that reports a failure
            }.onFailure {
                all = false
                AppLogger.e(TAG, "Could not undo the row for $name after a failed un-merge: ${it.message}")
            }
        }
        return all
    }

    /**
     * Publishes [staged] as [name] and returns its URI only when the published document reads back at the
     * staged size; otherwise removes whatever was published, logs why, and returns null.
     */
    private fun publishVerified(context: Context, folderUri: Uri, name: String, mime: String, staged: File): Uri? {
        val stagedSize = staged.length()
        val uri = SafHelper.publishStagedRecording(context, folderUri, name, mime, staged, com.baba.callvault.system.storage.StagingRegister.Caller.MERGE, durable = false) ?: run {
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
    private fun <T> openAll(context: Context, uris: List<Uri>, block: (List<java.io.FileDescriptor>) -> T): T {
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
    private suspend fun flatten(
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
            )
        }
        return MergeManifest.flatten(inputs, boundaries)
    }

    /**
     * Takes a merged input out of the library once the merged recording holds it (owner decision N2, option A).
     *
     * Its audio goes, and its catalog row, but NOT its sidecars, transcript, notes, tags, star, marks, speaker turns or
     * summary: those stay, hidden by [HiddenMergeParts], so un-merge gives them back. An input that was itself a
     * merge is different: un-merge returns its originals (whose data the new manifest now holds), never it, so its
     * old manifest is dropped first and then its own copied data goes with it.
     */
    private suspend fun retireMergedInput(context: Context, entry: RecordingEntry) {
        // Only the audio: its .md and .json stay beside it, like the rest of its kept data, because the .json is
        // written only when a call is recorded and could never be made again for un-merge. They go when the last
        // merged call holding this part is deleted for good (see HiddenMergeParts).
        deleteFiles(context, entry)
        // Its audio is gone, so a transcription checkpoint of it can never be resumed (G10-C §4.4); its kept transcript is not this.
        com.baba.callvault.transcription.PassCheckpoint.deleteFor(context, listOf(entry.displayName))
        val dao = RecordingDatabase.get(context).mergePartDao()
        if (dao.partsOf(entry.displayName).isNotEmpty()) {
            dao.deleteParts(entry.displayName)
            RecordingCatalog.removeName(context, entry.displayName, CascadeReason.MERGE_RETIRE_AFTER_CARRY)
            // Nothing will ever restore this merged input itself, so its own sidecars go with its data.
            RecordingSidecars.deleteFor(context, listOf(entry.displayName))
        } else {
            RecordingCatalog.forgetName(context, entry.displayName)
        }
    }

    private fun deleteFiles(context: Context, entry: RecordingEntry) {
        listOfNotNull(entry.localUri, entry.driveUri).forEach { raw ->
            val uri = Uri.parse(raw)
            SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, uri), entry.displayName)
        }
    }

    /** Deletes every copy of a recording and drops its catalog row. */
    private suspend fun removeEverywhere(context: Context, entry: RecordingEntry) {
        deleteFiles(context, entry)
        RecordingCatalog.removeName(context, entry.displayName, CascadeReason.MERGE_RETIRE_AFTER_CARRY)
    }

    /**
     * The name to publish under: the primary's, with the millisecond in its timestamp nudged.
     *
     * It would read more neatly to reuse the primary's name exactly — the merged call *is* that
     * conversation continued — but the primary is also part 1 of the merge, and reusing the name
     * makes it its own part. That self-reference bites twice: the manifest would say a recording is
     * contained in itself, and un-merging would delete the very metadata rows it needs to restore.
     * A distinct name costs nothing visible, because the template still parses and the date shown is
     * identical to the minute (see [MergeNaming]), and it keeps both of those cases from ever arising.
     */
    private suspend fun freeName(context: Context, primaryName: String): String {
        val dao = RecordingDatabase.get(context).recordingDao()
        val dot = primaryName.lastIndexOf('.')
        val stem = if (dot > 0) primaryName.substring(0, dot) else primaryName
        val ext = if (dot > 0) primaryName.substring(dot) else ""
        (1..999).forEach { bump ->
            val candidate = MergeNaming.bumpedStem(stem, bump) + ext
            if (dao.findByName(candidate) == null) return candidate
        }
        return primaryName
    }

    private fun mimeFor(extension: String) =
        if (extension.equals("ogg", ignoreCase = true)) "audio/ogg" else "audio/mp4"

    private fun cleanUp(descriptor: android.os.ParcelFileDescriptor, staging: File) {
        runCatching { descriptor.close() }
        staging.delete()
    }
}
