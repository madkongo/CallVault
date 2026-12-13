/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.UploadTombstones
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.RecordingNotificationHelper
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * Copies a finished recording from the local SAF folder to the Drive SAF folder and, when the storage
 * target is cloud-only, deletes the local source afterwards.
 *
 * The copy is idempotent and atomic (see [SafHelper.copyFileToFolder]), which matters because this
 * worker is retried: before that was true, every retry uploaded the recording *again*, so Google Drive
 * announced "saved a call" long after the call ended and the folder collected truncated twins.
 *
 * Retries are bounded by [CloudCopyPolicy.MAX_ATTEMPTS]. Giving up is reported to the user and leaves
 * the local file untouched — a recording that is only on the device is recoverable; one that is silently
 * absent from both places is not.
 */
class RecordingCopyWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        // G09-A F2: while the distribution is frozen nothing leaves the phone. success(), no retry; the lift copies it later.
        if (FreezeGate.holds(applicationContext, FrozenConsumer.DRIVE_COPY)) return Result.success()
        val result = copy()
        // The Wi-Fi notice is judged again after every copy run (round 2, M2): a copy that went through withdraws a true notice.
        com.baba.callvault.utils.runCatchingSuspend { DriveWifiWait.check(applicationContext) }
        return result
    }

    /**
     * BabApps #582 D4: the whole copy, from the first copier call to the last stamp or delete, runs under an upload lease on the name, so a
     * merge or un-merge that claims the call waits for it (its drain) instead of reading a file this copy is about to move. A refused lease
     * (the call is held, or unknown) queues the copy again with a growing pause (5 min, 30 min, 2 h, then 6 h); it is not a failure.
     */
    private suspend fun copy(): Result {
        val name = inputData.getString(KEY_NAME) ?: return Result.failure()
        val src = inputData.getString(KEY_SRC)?.toUri() ?: return Result.failure()
        val maxMs = UploadLeases.maxMsFor(runCatchingSuspend { SafHelper.fileSize(applicationContext, src) }.getOrDefault(0L))
        val lease = UploadLeases.acquire(applicationContext, name, maxMs) ?: run {
            StorageRouter.requeueBusyCopy(applicationContext, name, inputData)
            return Result.success()
        }
        this.lease = lease
        return try {
            copyLeased()
        } finally {
            UploadLeases.release(lease)
            this.lease = null
        }
    }

    /** This run's upload lease (D4), read by the stamp and the phone-copy delete in [finish]; one worker instance per run. */
    private var lease: UploadLeases.Lease? = null

    private suspend fun copyLeased(): Result {
        val src = inputData.getString(KEY_SRC)?.toUri() ?: return Result.failure()
        val destFolder = inputData.getString(KEY_DEST_FOLDER)?.toUri() ?: return Result.failure()
        val name = inputData.getString(KEY_NAME) ?: return Result.failure()
        val mime = inputData.getString(KEY_MIME) ?: DEFAULT_MIME
        val deleteLocal = inputData.getBoolean(KEY_DELETE_LOCAL, false)
        val isSidecar = inputData.getBoolean(KEY_IS_SIDECAR, false)
        val fromCatchUp = inputData.getBoolean(KEY_FROM_CATCH_UP, false)
        DriveNetworkRule.recordStart(applicationContext)

        val srcSize = SafHelper.fileSize(applicationContext, src)
        if (srcSize <= 0L) {
            // Either capture produced nothing or the source is gone. Uploading it would put an unplayable
            // file in the user's Drive and mark the recording as backed up; refusing is the honest answer.
            // This is also a terminal answer, not a retry: a source that is empty now stays empty, and
            // retrying one forever is what kept re-uploading recordings hours after the call.
            val gone = DocumentProbe.stateOf(applicationContext, src) == DocState.MISSING // a provider error is not "gone"
            val what = if (gone) SafeLine.of(DriveLines.RCW_WHY_GONE) else SafeLine.of(DriveLines.RCW_WHY_EMPTY, Arg.bytes(srcSize))
            AppLogger.e(TAG, "Not copying ${CallEndLog.safeName(name)} to Drive: $what")
            DriveCopyJournal.record(applicationContext, SafeLine.of(DriveLines.RCW_NOT_COPIED, Arg.recording(name), Arg.line(what)))
            return Result.failure()
        }

        // In the Drive copier process, like the sweep (see [DriveCopyService]): Drive's process dying must not
        // take the app with it. Not "Stop for now": that button belongs to the sweep's notification.
        // Kept open until the end: a phone copy goes only after a proof through this same copier (Q36, round 3).
        val copier = copierFactory?.invoke(applicationContext) ?: DriveCopyClient(applicationContext, honorStop = false)
        try {
            return copyWith(copier, src, destFolder, name, mime, srcSize, deleteLocal, isSidecar, fromCatchUp)
        } finally {
            copier.close()
        }
    }

    private suspend fun copyWith(
        copier: DriveCopier, src: Uri, destFolder: Uri, name: String, mime: String, srcSize: Long,
        deleteLocal: Boolean, isSidecar: Boolean, fromCatchUp: Boolean,
    ): Result {
        val started = SystemClock.elapsedRealtime()
        val recording = Arg.recording(name)
        val outcome = copier.call(
            DriveCopyProtocol.MSG_COPY,
            DriveCopyProtocol.copyRequest(
                DriveCopyProtocol.Request(src, destFolder, name, mime, srcSize, null, -1L, null, lookup = true),
            ),
            CloudCopyPolicy.fileTimeoutMs(srcSize),
        )
        var driveSize = -1L
        var driveMtime = -1L
        val copyResult = when (outcome) {
            is DriveCopyClient.Outcome.Reply -> DriveCopyProtocol.readCopyReply(outcome.data, name).let { (r, steps, size, mtime) ->
                driveSize = size
                driveMtime = mtime
                val resultWord = DriveLogArgs.word(
                    when (r) {
                        is SafHelper.CopyResult.Copied -> DriveLines.RCW_RESULT_COPIED
                        is SafHelper.CopyResult.AlreadyPresent -> DriveLines.RCW_RESULT_ALREADY_PRESENT
                        is SafHelper.CopyResult.Failed -> DriveLines.RCW_RESULT_FAILED
                    },
                )
                val failedReason =
                    if (r is SafHelper.CopyResult.Failed) Arg.line(SafeLine.of(DriveLines.RCW_FAILED_REASON_SUFFIX, DriveLogArgs.copyFailure(r.reason)))
                    else DriveLogArgs.word(DriveLines.W_EMPTY)
                val line: SafeLine = SafeLine.of(
                    DriveLines.RCW_COPY_DONE, recording, Arg.bytes(srcSize), Arg.ms(SystemClock.elapsedRealtime() - started), Arg.line(steps),
                    resultWord, failedReason, Arg.count(runAttemptCount + 1), Arg.flag(deleteLocal),
                )
                DriveCopyJournal.record(applicationContext, line)
                r
            }
            else -> {
                val timedOut = outcome is DriveCopyClient.Outcome.TimedOut
                SafHelper.CopyResult.Failed(if (timedOut) "Drive gave no answer in time" else "the Drive copier process died").also {
                    val why = DriveLogArgs.word(if (timedOut) DriveLines.RCW_WHY_NO_ANSWER else DriveLines.RCW_WHY_DIED)
                    val line: SafeLine = SafeLine.of(
                        DriveLines.RCW_COPY_FAILED, recording, Arg.bytes(srcSize), Arg.ms(SystemClock.elapsedRealtime() - started), why, Arg.count(runAttemptCount + 1),
                    )
                    DriveCopyJournal.record(applicationContext, line)
                }
            }
        }
        if (copyResult !is SafHelper.CopyResult.Failed) {
            DriveBackupNotice.onDriveReached(applicationContext, SafeLine.of(DriveLines.HOW_AFTER_CALL, recording))
        }
        return when (val result = copyResult) {
            is SafHelper.CopyResult.AlreadyPresent -> {
                if (FolderOverlap.isSameFile(applicationContext, src, result.uri)) {
                    // The "Drive" folder is the recording folder: the copy we found is the recording itself.
                    // Deleting it now would delete the only copy (Xiaomi report, 2026-11-04). Keep it.
                    AppLogger.e(TAG, "${CallEndLog.safeName(name)}: the Drive folder is the recording folder; keeping the device copy, nothing uploaded")
                    DriveCopyJournal.record(applicationContext, SafeLine.of(DriveLines.RCW_DRIVE_IS_RECORDING_FOLDER, recording))
                    return Result.success()
                }
                val sidecarTrash = if (isSidecar) sidecarTrash(name) else SidecarTrash.NOT_TRASHED
                if (sidecarTrash == SidecarTrash.TRASHED) return Result.success()
                AppLogger.i(TAG, "${CallEndLog.safeName(name)} is already in Drive; not uploading it again")
                // Found by NAME (round 3, R2-H1 and Q36): a stale or lying entry looks exactly like this. Its size is recorded only if
                // this run's proof verifies it, so retention, the size cap and UnstarRisk treat an unproven copy as absent.
                finish(copier, name, result.uri, deleteLocal && sidecarTrash != SidecarTrash.UNKNOWN, src, isSidecar, driveSize, foundByName = true)
            }

            is SafHelper.CopyResult.Copied -> {
                val sidecarTrash = if (isSidecar) sidecarTrash(name) else SidecarTrash.NOT_TRASHED
                if (sidecarTrash == SidecarTrash.TRASHED) return Result.success()
                // The call was deleted while this upload ran (BabApps #548): what just landed on Drive is not stamped, it is removed.
                if (removedBecauseDeleted(name, src, srcSize, result.uri, isSidecar)) return Result.success()
                AppLogger.i(TAG, "Recording copied to Drive (${CallEndLog.safeName(name)}, ${result.bytes} bytes, deleteLocal=$deleteLocal)")
                // A details file whose call's trash state is unknown is uploaded but its phone copy stays (unknown never deletes).
                finish(copier, name, result.uri, deleteLocal && sidecarTrash != SidecarTrash.UNKNOWN, src, isSidecar, driveSize, foundByName = false, driveMtime = driveMtime)
            }

            is SafHelper.CopyResult.Failed -> giveUpOrRetry(name, result.reason, isSidecar, fromCatchUp)
        }
    }

    /** Records the Drive copy on the catalog row and drops the local source when the target is cloud-only. */
    private suspend fun finish(
        copier: DriveCopier,
        name: String,
        driveUri: Uri,
        deleteLocal: Boolean,
        src: Uri,
        isSidecar: Boolean,
        driveSize: Long,
        foundByName: Boolean,
        driveMtime: Long = -1L,
    ): Result {
        val recording = Arg.recording(name)
        // SAF providers can refuse deletion. Do not remove the local catalog
        // reference unless deletion actually completed; otherwise the UI loses
        // track of a recording that still exists on the phone.
        //
        // And the device copy goes only when Drive itself reported a document of the same length: a copy call
        // that returned is not proof (see [CloudCopyPolicy.mayDeleteLocal]). The sidecar's size is the source's.
        val verified = CloudCopyPolicy.mayDeleteLocal(driveSize, SafHelper.fileSize(applicationContext, src))
        // The "Drive copy" may be the device file reached through a second provider (review C55): then it is the only copy.
        val isSameFile = deleteLocal && FolderOverlap.isSameFile(applicationContext, src, driveUri)
        // T5 step 5 (G16 §4.2): only an own file leaves the phone. The after-call copy never carries a foreign file (Immediate mode
        // never uploads one), but an UNKNOWN one (an own write whose catalog row failed) and an unreadable catalog keep the device copy.
        // A sidecar belongs to its recording, which CallVault wrote.
        val owner = if (deleteLocal && verified && !isSameFile && !isSidecar) FileOwnership.classOfOne(applicationContext, name) else Ownership.OWN
        val mayLeave = CloudCopyPolicy.mayLeaveThePhone(owner, otherAudioConfirmed = false)
        // Q36 (round 3): a recording's phone copy goes only after a proof made in THIS run (MSG_VERIFY per PROOF_MODE), never on a name
        // lookup or a size the copier read back. A sidecar is not a recording: its size check stays as before.
        val proof = if (!isSidecar && (foundByName || (deleteLocal && verified && !isSameFile && mayLeave))) {
            CopyProof.verify(applicationContext, copier, name, src, SafHelper.fileSize(applicationContext, src), driveUri, ::journal)
        } else null
        val proven = isSidecar || proof?.verified == true
        // G10-F r4 (R3-M2): a transcription that still needs this recording's audio keeps the phone copy, asked for this one name right
        // before the delete, the same question T4's MoveProof asks. Pending, unknown or a throw keeps it; the regular move takes it later.
        // A call still waiting for its answer keeps its phone copy (Drive-only mode) for at most min(the chosen period, 7 days); an
        // unreadable store keeps it too (BabApps #548, H1 and M1).
        val heldKeeps = !isSidecar && deleteLocal && AfterCallDecisions.keepsDeviceCopyOrNull(applicationContext, name) != false
        val stillNeeded = !isSidecar && deleteLocal && verified && !isSameFile && mayLeave && proven &&
            (heldKeeps || com.baba.callvault.utils.runCatchingSuspend {
                AfterCallPendingSeam.binding.pendingNow(applicationContext, name, System.currentTimeMillis())
            }.getOrDefault(true))
        if (heldKeeps && deleteLocal) DriveCopyJournal.record(applicationContext, SafeLine.of(CallLines.RCW_DEVICE_KEPT_HELD, recording))
        val localDocument = if (deleteLocal && verified && !isSameFile && mayLeave && proven && !stillNeeded) {
            DocumentFile.fromSingleUri(applicationContext, src)
        } else null
        // Drive's own length, or none: the device size here would let retention treat an unconfirmed upload
        // as proof the call is in Drive (review C7). A copy found by name gets a size only when this run proved it (R2-H1).
        val recorded = if (foundByName && !isSidecar && proof?.verified != true) null else CloudCopyPolicy.driveSizeToRecord(driveSize)
        if (!isSidecar && recorded == null) {
            AppLogger.w(TAG, "${CallEndLog.safeName(name)}: Drive reported no size for its copy; recorded without one, so the device copy is not yet treated as backed up")
        }
        if (driveSize == 0L) {
            // A 0-byte Drive document is what an upload still settling, or an interrupted one, looks like (quirk Q47). It is
            // not replaced here (deleting it lost recordings); SafHelper replaces one only after a day and a whole new copy (EmptyDriveCopyPolicy). Say so always-on instead of letting it pass as a copy.
            val line: SafeLine = SafeLine.of(DriveLines.RCW_ZERO_BYTES, recording)
            AppLogger.w(TAG, line.render())
            DriveCopyJournal.record(applicationContext, line)
        }
        // The copy worked: a catch-up episode for this name is over (G16 §4.4).
        if (!isSidecar) com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.data.recordings.db.RecordingDatabase.get(applicationContext).driveCatchUpDao().delete(name) }
        // The catalog is stamped before the device copy goes and the local link cleared after (review C50); a sidecar has
        // no catalog row of its own (it belongs to its recording, stamped when the audio uploaded).
        // #539 F7/A5: each stamp asks the trash first, under the delete lock: a call moved to the trash while this upload ran gets the
        // landed document added to its trash entry (never markDrive, which would put the call back), and its phone copy is not deleted.
        var notStamped = false
        val deletedLocally = CloudCopyPolicy.stampAndDelete(
            isSidecar = isSidecar,
            mayDelete = localDocument != null,
            stamp = { clearLocal ->
                if (!notStamped) {
                    val verdict = TrashStampGate.stampUnlessTrashed(applicationContext, TrashStampGate.Reader.COPY, name, driveUri, driveSize, driveMtime, src, lease) {
                        RecordingCatalog.markDrive(applicationContext, name, driveUri, recorded, deleteLocalAfter = clearLocal, origin = com.baba.callvault.data.recordings.db.RecordingOrigin.DRIVE_SEEN, lease = lease)
                    }
                    notStamped = verdict != TrashStampGate.Verdict.NOT_TRASHED
                }
            },
            // Under the delete lock a merge or un-merge takes its claim through: a call claimed since the stamp keeps its phone copy. The
            // lease lets the stamp pass a draining claim, never this delete (F7): the next move decides once the run is over.
            delete = {
                !notStamped && (
                    com.baba.callvault.data.merge.MergeGuard.unlessHeld(applicationContext, name, com.baba.callvault.data.merge.MergeGuard.Act.DEVICE_DELETE, lease) {
                        SafHelper.deleteDocument(localDocument!!, "the device copy of ${CallEndLog.safeName(name)}")
                    } ?: false.also { CallEndLog.record(applicationContext, SafeLine.of(com.baba.callvault.utils.safelog.templates.UnMergeLines.RCW_DEVICE_KEPT_HELD)) }
                    )
            },
        )
        // Trashed (the gate said so always-on) or unknown: nothing more is recorded for a call that is not in the library.
        if (notStamped) return Result.success()
        // A held call's own upload: remember exactly what we put on Drive, so a timeout delete can prove the file is unchanged (R2-H1).
        if (!foundByName && verified) recordUploadIdentity(name, driveUri, driveSize, driveMtime)
        // Strong evidence for this Drive copy (Q36, round 4): a VERIFIED proof, or our own fresh upload whose full size Drive reported.
        if (!isSidecar) {
            val srcSize = SafHelper.fileSize(applicationContext, src)
            when {
                proof?.verified == true -> DriveEvidence.record(applicationContext, name, driveUri, srcSize, DriveEvidence.PROOF, providerMtime = proof.mtime)
                !foundByName && verified -> DriveEvidence.record(applicationContext, name, driveUri, srcSize, DriveEvidence.UPLOAD, driveSize, driveMtime)
            }
        }
        if (deleteLocal) {
            val proofWhy: Arg = proof?.let { Arg.line(it.why) } ?: DriveLogArgs.word(DriveLines.W_NOT_RUN)
            val line: SafeLine = when {
                deletedLocally -> SafeLine.of(DriveLines.RCW_DEVICE_DELETED, recording, Arg.bytes(driveSize))
                stillNeeded -> SafeLine.of(DriveLines.RCW_DEVICE_KEPT_NEEDED, recording)
                isSameFile -> SafeLine.of(DriveLines.RCW_DEVICE_KEPT_SAME_FILE, recording)
                verified && !mayLeave -> SafeLine.of(DriveLines.RCW_DEVICE_KEPT_ORIGIN, recording, DriveLogArgs.word(originWord(owner)))
                verified && !proven -> SafeLine.of(DriveLines.RCW_DEVICE_KEPT_NO_PROOF, recording, proofWhy)
                !verified -> SafeLine.of(DriveLines.RCW_DEVICE_KEPT_UNVERIFIED, recording, Arg.bytes(driveSize))
                else -> SafeLine.of(DriveLines.RCW_DEVICE_KEPT_REFUSED, recording)
            }
            DriveCopyJournal.record(applicationContext, line)
        }
        return Result.success()
    }

    private enum class SidecarTrash { NOT_TRASHED, TRASHED, UNKNOWN }

    /**
     * #539: whether the sidecar [name] belongs to a call in the trash. TRASHED: its phone copy is left where it is (part A moves or
     * keeps it with its recording) and nothing else is done; what landed on Drive stays beside the Drive audio. UNKNOWN: uploaded,
     * never deleted.
     */

    private suspend fun sidecarTrash(name: String): SidecarTrash {
        val snapshot = com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(applicationContext)
        if (snapshot == null) {
            // Unknown: the details file is still uploaded (review M5: backups never stop because the trash cannot be read), but its
            // phone copy is not deleted.
            TrashStampGate.unknown(applicationContext, TrashStampGate.Reader.COPY)
            return SidecarTrash.UNKNOWN
        }
        val trashed = com.baba.callvault.services.recording.aftercall.AfterCallPolicy.isHeldFile(name, snapshot.names)
        if (trashed) TrashStampGate.skipped(applicationContext, TrashStampGate.Reader.COPY, 1)
        return if (trashed) SidecarTrash.TRASHED else SidecarTrash.NOT_TRASHED
    }

    /** Stores a held call's upload identity (audio or its .json). Nothing happens for a call that is not held; a failed write is logged. */
    private fun recordUploadIdentity(name: String, driveUri: Uri, driveSize: Long, driveMtime: Long) {
        val stored = AfterCallDecisions.recordUpload(applicationContext, name, driveUri.toString(), driveSize, driveMtime) ?: return
        if (!stored) DriveCopyJournal.record(applicationContext, SafeLine.of(CallLines.AFTERCALL_UPLOAD_ID_FAILED, Arg.recording(name)))
    }

    /**
     * True when the call was deleted while this upload ran and the Drive document it just made was therefore deleted (journalled).
     * The tombstone must match the uploaded SOURCE (document and size), so a newer file of the same name is never touched. An
     * unreadable tombstone returns false: the copy is kept and stamped, visible in the library, never an invisible orphan.
     */
    private suspend fun removedBecauseDeleted(name: String, src: Uri, srcSize: Long, driveUri: Uri, isSidecar: Boolean): Boolean {
        // An automatic delete: it waits while a distribution freeze holds (the upload then stays on Drive, the safe side).
        if (com.baba.callvault.data.settings.FreezeGate.holds(applicationContext, com.baba.callvault.data.settings.FrozenConsumer.UPLOAD_TOMBSTONE)) return false
        val matched = if (isSidecar) {
            val live = UploadTombstones.liveNamesOrNull(applicationContext)
            live?.any { com.baba.callvault.system.interop.MetadataSidecar.sidecarNameFor(it) == name }
        } else {
            UploadTombstones.matchesOrNull(applicationContext, name, UploadTombstones.Source(RecordingDeleter.keyOf(src), srcSize))
        }
        if (matched == null) {
            DriveCopyJournal.record(applicationContext, SafeLine.of(CallLines.RCW_TOMBSTONE_UNREADABLE, Arg.recording(name)))
            return false
        }
        if (!matched) return false
        val removed = DocumentFile.fromSingleUri(applicationContext, driveUri)?.let { SafHelper.deleteDocument(it, "the Drive copy of ${CallEndLog.safeName(name)}") } == true
        DriveCopyJournal.record(applicationContext, SafeLine.of(CallLines.RCW_TOMBSTONED, Arg.recording(name)))
        // A delete that was refused leaves the document: stamp it so it is visible, never an invisible orphan.
        return removed
    }

    /**
     * Asks for another retry while the budget lasts, and reports an honest failure once it is spent —
     * rather than retrying until the end of time, which is what filled Drive with duplicates.
     */
    private suspend fun giveUpOrRetry(name: String, reason: String, isSidecar: Boolean, fromCatchUp: Boolean): Result {
        val recording = Arg.recording(name)
        val why = DriveLogArgs.copyFailure(reason)
        if (!CloudCopyPolicy.isLastAttempt(runAttemptCount)) {
            AppLogger.w(TAG, "Copy of ${CallEndLog.safeName(name)} to Drive failed ($reason); retrying (attempt ${runAttemptCount + 1})")
            DriveCopyJournal.record(applicationContext, SafeLine.of(DriveLines.RCW_RETRY, recording, why, Arg.count(runAttemptCount + 1), Arg.count(CloudCopyPolicy.MAX_ATTEMPTS)))
            return Result.retry()
        }
        AppLogger.e(TAG, "Giving up on copying ${CallEndLog.safeName(name)} to Drive after ${runAttemptCount + 1} attempts ($reason). The device copy is kept.")
        DriveCopyJournal.record(applicationContext, SafeLine.of(DriveLines.RCW_GAVE_UP, recording, Arg.count(runAttemptCount + 1), why))
        // Only the audio copy is worth interrupting the user over. A sidecar that misses Drive is a
        // details/transcript file whose recording is already backed up; log it and stay quiet.
        if (!isSidecar && !mayPostGiveUpNotice(applicationContext, name, fromCatchUp, System.currentTimeMillis())) {
            DriveCopyJournal.record(applicationContext, SafeLine.of(DriveLines.RCW_NOTICE_ALREADY_SHOWN, recording))
        } else if (!isSidecar) {
            runCatching {
                RecordingNotificationHelper(applicationContext)
                    .showErrorNotice(R.string.recording_error_drive_copy_failed, com.baba.callvault.services.recording.NoticeRoute.NONE)
            }.onFailure { AppLogger.w(TAG, "Could not warn about the failed Drive copy: ${it.message}") }
        }
        return Result.failure()
    }

    private fun journal(line: SafeLine) = DriveCopyJournal.record(applicationContext, line)

    /** The owner as the word the line has always printed (`own`, `foreign`, `unknown`). */
    private fun originWord(owner: Ownership): DriveLines = when (owner) {
        Ownership.OWN -> DriveLines.W_ORIGIN_OWN
        Ownership.FOREIGN -> DriveLines.W_ORIGIN_FOREIGN
        Ownership.UNKNOWN -> DriveLines.W_ORIGIN_UNKNOWN
    }

    companion object {
        private const val TAG = "CV:RecordingCopyWorker"
        private const val DEFAULT_MIME = "audio/ogg"
        const val KEY_SRC = "srcUri"
        const val KEY_DEST_FOLDER = "destFolderUri"
        const val KEY_NAME = "displayName"
        const val KEY_MIME = "mimeType"
        const val KEY_DELETE_LOCAL = "deleteLocalAfter"
        const val KEY_IS_SIDECAR = "isSidecar"

        /** Tests only: stands in for the `:drive` copier. Null (the real [DriveCopyClient]) in the app. */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var copierFactory: ((android.content.Context) -> DriveCopier)? = null

        /** The copy was queued by the catch-up (G16 §4.4): its give-up notice is posted once per failure episode. */
        const val KEY_FROM_CATCH_UP = "fromCatchUp"

        /** BabApps #582 D4: how many times in a row this copy was queued again because a merge or un-merge held its call. */
        const val KEY_BUSY_REQUEUES = "busyRequeues"

        /**
         * Whether a give-up may notify (M5b): an after-call copy always may; a catch-up copy only when its name's episode has not
         * notified yet, claimed atomically in `drive_catchup`. An unreadable table notifies (a missed warning is worse than a second).
         */
        internal suspend fun mayPostGiveUpNotice(context: android.content.Context, name: String, fromCatchUp: Boolean, now: Long): Boolean {
            if (!fromCatchUp) return true
            val dao = com.baba.callvault.data.recordings.db.RecordingDatabase.get(context).driveCatchUpDao()
            return com.baba.callvault.utils.runCatchingSuspend { dao.find(name) == null || dao.claimNotice(name, now) == 1 }.getOrDefault(true)
        }
    }
}
