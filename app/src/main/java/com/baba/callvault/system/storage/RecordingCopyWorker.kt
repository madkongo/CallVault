/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.services.recording.RecordingNotificationHelper
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine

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
        val result = copy()
        // The Wi-Fi notice is judged again after every copy run (round 2, M2): a copy that went through withdraws a true notice.
        com.baba.callvault.utils.runCatchingSuspend { DriveWifiWait.check(applicationContext) }
        return result
    }

    private suspend fun copy(): Result {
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
            val what = if (gone) "the source file is gone" else "the source is empty (size=$srcSize)"
            AppLogger.e(TAG, "Not copying ${CallEndLog.safeName(name)} to Drive: $what")
            DriveCopyJournal.record(applicationContext, "${CallEndLog.safeName(name)} not copied after the call: $what")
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

    @LegacyAlwaysOnLine
    private suspend fun copyWith(
        copier: DriveCopier, src: Uri, destFolder: Uri, name: String, mime: String, srcSize: Long,
        deleteLocal: Boolean, isSidecar: Boolean, fromCatchUp: Boolean,
    ): Result {
        val started = SystemClock.elapsedRealtime()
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
                DriveCopyJournal.record(
                    applicationContext,
                    "copy ${CallEndLog.safeName(name)} ${srcSize}B total=${SystemClock.elapsedRealtime() - started}ms $steps -> ${r.javaClass.simpleName}" +
                        (if (r is SafHelper.CopyResult.Failed) " (${r.reason})" else "") + " (after the call, attempt ${runAttemptCount + 1}, deleteLocal=$deleteLocal)",
                )
                r
            }
            else -> SafHelper.CopyResult.Failed(
                if (outcome is DriveCopyClient.Outcome.TimedOut) "Drive gave no answer in time" else "the Drive copier process died",
            ).also {
                DriveCopyJournal.record(applicationContext, "copy ${CallEndLog.safeName(name)} ${srcSize}B FAILED after ${SystemClock.elapsedRealtime() - started}ms (${it.reason}; after the call, attempt ${runAttemptCount + 1})")
            }
        }
        if (copyResult !is SafHelper.CopyResult.Failed) {
            DriveBackupNotice.onDriveReached(applicationContext, "${CallEndLog.safeName(name)} reached Drive after the call")
        }
        return when (val result = copyResult) {
            is SafHelper.CopyResult.AlreadyPresent -> {
                if (FolderOverlap.isSameFile(applicationContext, src, result.uri)) {
                    // The "Drive" folder is the recording folder: the copy we found is the recording itself.
                    // Deleting it now would delete the only copy (Xiaomi report, 2026-11-04). Keep it.
                    AppLogger.e(TAG, "${CallEndLog.safeName(name)}: the Drive folder is the recording folder; keeping the device copy, nothing uploaded")
                    DriveCopyJournal.record(applicationContext, "${CallEndLog.safeName(name)}: the Drive folder is the recording folder; device copy kept, nothing uploaded")
                    return Result.success()
                }
                AppLogger.i(TAG, "${CallEndLog.safeName(name)} is already in Drive; not uploading it again")
                // Found by NAME (round 3, R2-H1 and Q36): a stale or lying entry looks exactly like this. Its size is recorded only if
                // this run's proof verifies it, so retention, the size cap and UnstarRisk treat an unproven copy as absent.
                finish(copier, name, result.uri, deleteLocal, src, isSidecar, driveSize, foundByName = true)
            }

            is SafHelper.CopyResult.Copied -> {
                AppLogger.i(TAG, "Recording copied to Drive (${CallEndLog.safeName(name)}, ${result.bytes} bytes, deleteLocal=$deleteLocal)")
                finish(copier, name, result.uri, deleteLocal, src, isSidecar, driveSize, foundByName = false, driveMtime = driveMtime)
            }

            is SafHelper.CopyResult.Failed -> giveUpOrRetry(name, result.reason, isSidecar, fromCatchUp)
        }
    }

    /** Records the Drive copy on the catalog row and drops the local source when the target is cloud-only. */
    @LegacyAlwaysOnLine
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
            CopyProof.verify(applicationContext, copier, name, src, SafHelper.fileSize(applicationContext, src), driveUri) { DriveCopyJournal.record(applicationContext, it) }
        } else null
        val proven = isSidecar || proof?.verified == true
        // G10-F r4 (R3-M2): a transcription that still needs this recording's audio keeps the phone copy, asked for this one name right
        // before the delete, the same question T4's MoveProof asks. Pending, unknown or a throw keeps it; the regular move takes it later.
        val stillNeeded = !isSidecar && deleteLocal && verified && !isSameFile && mayLeave && proven &&
            com.baba.callvault.utils.runCatchingSuspend {
                AfterCallPendingSeam.binding.pendingNow(applicationContext, name, System.currentTimeMillis())
            }.getOrDefault(true)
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
            val line = "${CallEndLog.safeName(name)}: Drive copy reads 0 bytes; not treated as a verified copy, the device copy is kept (after the call)"
            AppLogger.w(TAG, line)
            DriveCopyJournal.record(applicationContext, line)
        }
        // The copy worked: a catch-up episode for this name is over (G16 §4.4).
        if (!isSidecar) com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.data.recordings.db.RecordingDatabase.get(applicationContext).driveCatchUpDao().delete(name) }
        // The catalog is stamped before the device copy goes and the local link cleared after (review C50); a sidecar has
        // no catalog row of its own (it belongs to its recording, stamped when the audio uploaded).
        val deletedLocally = CloudCopyPolicy.stampAndDelete(
            isSidecar = isSidecar,
            mayDelete = localDocument != null,
            stamp = { clearLocal -> RecordingCatalog.markDrive(applicationContext, name, driveUri, recorded, deleteLocalAfter = clearLocal, origin = com.baba.callvault.data.recordings.db.RecordingOrigin.DRIVE_SEEN) },
            delete = { SafHelper.deleteDocument(localDocument!!, "the device copy of ${CallEndLog.safeName(name)}") },
        )
        // Strong evidence for this Drive copy (Q36, round 4): a VERIFIED proof, or our own fresh upload whose full size Drive reported.
        if (!isSidecar) {
            val srcSize = SafHelper.fileSize(applicationContext, src)
            when {
                proof?.verified == true -> DriveEvidence.record(applicationContext, name, driveUri, srcSize, DriveEvidence.PROOF, providerMtime = proof.mtime)
                !foundByName && verified -> DriveEvidence.record(applicationContext, name, driveUri, srcSize, DriveEvidence.UPLOAD, driveSize, driveMtime)
            }
        }
        if (deleteLocal) {
            DriveCopyJournal.record(
                applicationContext,
                "device copy of ${CallEndLog.safeName(name)} " + when {
                    deletedLocally -> "DELETED after Drive reported $driveSize bytes (after the call)"
                    stillNeeded -> "KEPT: a transcription still needs it; the move proof takes it later (after the call)"
                    isSameFile -> "KEPT: the Drive copy is the same file as the device file (or could not be told apart from it; after the call)"
                    verified && !mayLeave -> "KEPT: its origin is ${owner.toString().lowercase()}, so it is copied only (after the call)"
                    verified && !proven -> "KEPT: no proof in this run (${proof?.why ?: "not run"}); the move proof decides later (after the call)"
                    !verified -> "KEPT: Drive reports $driveSize bytes, which does not match the device file (not verified; after the call)"
                    else -> "KEPT: the provider refused the delete (after the call)"
                },
            )
        }
        return Result.success()
    }

    /**
     * Asks for another retry while the budget lasts, and reports an honest failure once it is spent —
     * rather than retrying until the end of time, which is what filled Drive with duplicates.
     */
    @LegacyAlwaysOnLine
    private suspend fun giveUpOrRetry(name: String, reason: String, isSidecar: Boolean, fromCatchUp: Boolean): Result {
        if (!CloudCopyPolicy.isLastAttempt(runAttemptCount)) {
            AppLogger.w(TAG, "Copy of ${CallEndLog.safeName(name)} to Drive failed ($reason); retrying (attempt ${runAttemptCount + 1})")
            DriveCopyJournal.record(applicationContext, "${CallEndLog.safeName(name)} after the call: failed ($reason); will retry (attempt ${runAttemptCount + 1} of ${CloudCopyPolicy.MAX_ATTEMPTS})")
            return Result.retry()
        }
        AppLogger.e(TAG, "Giving up on copying ${CallEndLog.safeName(name)} to Drive after ${runAttemptCount + 1} attempts ($reason). The device copy is kept.")
        DriveCopyJournal.record(applicationContext, "${CallEndLog.safeName(name)} after the call: GAVE UP after ${runAttemptCount + 1} attempts ($reason); the device copy is kept")
        // Only the audio copy is worth interrupting the user over. A sidecar that misses Drive is a
        // details/transcript file whose recording is already backed up; log it and stay quiet.
        if (!isSidecar && !mayPostGiveUpNotice(applicationContext, name, fromCatchUp, System.currentTimeMillis())) {
            DriveCopyJournal.record(applicationContext, "${CallEndLog.safeName(name)} after a catch-up: the give-up notice was already shown in this failure episode")
        } else if (!isSidecar) {
            runCatching {
                RecordingNotificationHelper(applicationContext)
                    .showErrorNotification(applicationContext.getString(R.string.recording_error_drive_copy_failed))
            }.onFailure { AppLogger.w(TAG, "Could not warn about the failed Drive copy: ${it.message}") }
        }
        return Result.failure()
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
