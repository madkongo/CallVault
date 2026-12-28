/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.isAfterCallBackupWhileWaiting
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import android.content.Context
import android.media.AudioManager
import android.telephony.TelephonyManager
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.system.updates.CallInProgressGate
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import com.baba.callvault.transcription.HeavyWorkNotification
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines
import kotlin.coroutines.cancellation.CancellationException
import com.baba.callvault.utils.workerStopReason

/**
 * Batch/scheduled equivalent of [RecordingCopyWorker]. Walks the device recording folder and copies
 * every audio file that is not yet present (by display name) in the Drive folder, using the same
 * [SafHelper.copyFileToFolder] mechanism. After a successful copy it deletes the local source when the
 * storage target is [StorageTarget.DRIVE] (DRIVE = cloud only); [StorageTarget.BOTH] keeps the local copy.
 *
 * Robust by design: no-op when folders are unconfigured or the target is LOCAL; individual file errors
 * are logged and skipped; a copy failure yields [Result.retry] so WorkManager backoff re-runs the sweep.
 *
 * Every way a run can start, end or not start at all writes a line to [DriveCopyJournal] (always on): the
 * drive1 build gave up at its first step on a user's phone, 14 times, and the log could not say why.
 */
class SyncSweepWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    /** When a recording started, from its name; null for a name that does not carry it (custom templates, sidecars). */
    private fun startedAtOf(name: String): Long? = runCatching { com.baba.callvault.data.recordings.RecordingsRepository.parseName(name).startedAtMillis }.getOrNull()

    private fun journal(line: SafeLine) = DriveCopyJournal.record(applicationContext, line)

    /** G16 §5.3: this run's gap lines, in the Drive journal beside the copy lines. Observation only. */
    private val gap by lazy { WorkerGapLog.typed("sync", ::journal, WorkerGapLog.PrefsFreezeStore(applicationContext)) }

    /** The one owner of this run's foreground start (BabApps #576): see [com.baba.callvault.utils.ForegroundPromotion]. */
    private val promotion = com.baba.callvault.utils.ForegroundPromotion(this)

    override suspend fun doWork(): Result = promotion.settling { runWork() }

    private suspend fun runWork(): Result {
        if (FreezeGate.holds(applicationContext, FrozenConsumer.SYNC_SWEEP)) return Result.success()
        val sweepStart = SystemClock.elapsedRealtime()
        // Before any copier call: a press can only come from this run's own copy notification, which is posted
        // after the listing, so anything set now is an earlier run's press (review C21).
        if (DriveCopyStop.isRequested()) journal(SafeLine.of(DriveLines.SWEEP_STOP_STILL_SET))
        DriveCopyStop.reset()
        DriveNetworkRule.recordStart(applicationContext)
        val prefs = AppPreferences(applicationContext)
        val target = prefs.getStorageTarget()
        val sourceFolderUri = prefs.getRecordingFolderUri()
        val driveFolderUri = prefs.getDriveFolderUri()
        // WorkManager only starts this once its network constraint is met, so reaching this line IS "the
        // constraints were met"; the network is read as well, because "connected" is not "validated".
        journal(
            SafeLine.of(
                DriveLines.SWEEP_BEGIN, Arg.count(runAttemptCount + 1), Arg.code(target), Arg.flag(target == StorageTarget.DRIVE),
                Arg.line(DriveDiagnostics.network(applicationContext)),
                Arg.line(DriveDiagnostics.uriTag(driveFolderUri)), Arg.line(DriveDiagnostics.permission(applicationContext, driveFolderUri)),
                Arg.line(DriveDiagnostics.uriTag(sourceFolderUri)), Arg.line(DriveDiagnostics.permission(applicationContext, sourceFolderUri)),
                Arg.line(DriveDiagnostics.memory(applicationContext)),
            ),
        )
        journal(SafeLine.of(DriveLines.SWEEP_COPIER_EXITS, Arg.line(DriveDiagnostics.copierExits(applicationContext))))
        return try {
            val result = run(target, sourceFolderUri, driveFolderUri, sweepStart)
            journal(SafeLine.of(DriveLines.SWEEP_END, Arg.line(describe(result)), Arg.ms(SystemClock.elapsedRealtime() - sweepStart)))
            com.baba.callvault.utils.runCatchingSuspend { DriveWifiWait.check(applicationContext) } // round 2, M2
            result
        } catch (e: CancellationException) {
            // WorkManager stopped the run (a changed schedule, lost constraint, the system's job limit).
            journal(SafeLine.of(DriveLines.SWEEP_CANCELLED, Arg.ms(SystemClock.elapsedRealtime() - sweepStart), Arg.status(workerStopReason()), Arg.count(runAttemptCount + 1)))
            throw e
        } catch (t: Throwable) {
            val again = CloudCopyPolicy.shouldRetryListFailure(runAttemptCount)
            journal(SafeLine.of(DriveLines.SWEEP_CRASHED, Arg.ms(SystemClock.elapsedRealtime() - sweepStart), Arg.failure(t), DriveLogArgs.word(if (again) DriveLines.W_WILL_RETRY else DriveLines.W_GIVING_UP_UNTIL_NEXT)))
            AppLogger.e(TAG, "Sweep crashed", t)
            if (DriveBackupNotice.isGivingUp(runAttemptCount)) {
                DriveBackupNotice.onGaveUp(
                    applicationContext, DriveBackupNotice.Reason.ERROR, SafeLine.of(DriveLines.BN_WHY_SWEEP_CRASHED, Arg.failure(t)),
                    detail = CallEndLog.failureClass(t),
                )
            }
            if (again) Result.retry() else Result.success()
        } finally {
            gap.finish()
        }
    }

    private suspend fun run(
        target: StorageTarget,
        sourceFolderUri: android.net.Uri?,
        driveFolderUri: android.net.Uri?,
        sweepStart: Long,
    ): Result {
        if (target == StorageTarget.LOCAL) {
            AppLogger.i(TAG, "Storage target is LOCAL; nothing to sweep.")
            journal(SafeLine.of(DriveLines.SWEEP_SKIPPED_LOCAL))
            return Result.success()
        }

        if (sourceFolderUri == null || driveFolderUri == null) {
            AppLogger.w(TAG, "Sweep skipped: source or Drive folder not configured (source=$sourceFolderUri drive=$driveFolderUri).")
            journal(SafeLine.of(DriveLines.SWEEP_SKIPPED_NOT_CONFIGURED, Arg.flag(sourceFolderUri != null), Arg.flag(driveFolderUri != null)))
            return Result.success()
        }
        if (FolderOverlap.overlaps(sourceFolderUri, driveFolderUri)) {
            // Copying a folder into itself (or into a folder inside it) only ever finds the recordings
            // themselves, and Drive-only would then delete them. See [FolderOverlap].
            AppLogger.e(TAG, "Sweep skipped: the Drive folder is the recording folder or overlaps it.")
            journal(SafeLine.of(DriveLines.SWEEP_SKIPPED_OVERLAP))
            return Result.success()
        }
        val sourceDir = DocumentFile.fromTreeUri(applicationContext, sourceFolderUri)
        if (sourceDir == null || !sourceDir.exists()) {
            AppLogger.w(TAG, "Source recording folder inaccessible; nothing to sweep.")
            journal(SafeLine.of(DriveLines.SWEEP_SKIPPED_NOT_ACCESSIBLE, Arg.flag(sourceDir != null)))
            return Result.success()
        }

        // Everything that talks to Google Drive's provider happens in the copier process (see
        // [DriveCopyService]): when Drive's process dies Android kills the process that holds a connection
        // to it, and that must never be this one, which also records calls (review C11).
        var copier: DriveCopier? = null
        try {
            return sweep(
                { (copierFactory?.invoke(applicationContext) ?: DriveCopyClient(applicationContext)).also { copier = it } },
                target, sourceDir, driveFolderUri, sweepStart,
            )
        } finally {
            copier?.close()
        }
    }

    /**
     * A phone or app call is in progress: the update installer's rule ([CallInProgressGate]: telephony
     * off-hook or ringing, or a VoIP recording running) plus the call audio modes the after-call pop-up uses
     * ([AfterCallPolicy.isCallAudioMode]), because telephony reads idle during an app call that is not recorded.
     */
    private fun isCallInProgress(): Boolean {
        val telephony = runCatching {
            applicationContext.getSystemService(TelephonyManager::class.java)?.callState ?: TelephonyManager.CALL_STATE_IDLE
        }.getOrElse {
            AppLogger.w(TAG, "Could not read the call state: ${it.message}")
            TelephonyManager.CALL_STATE_IDLE
        }
        val voip = runCatching { VoipRecordingCoordinator.isRecording }.getOrDefault(false)
        val mode = runCatching {
            applicationContext.getSystemService(AudioManager::class.java)?.mode ?: AudioManager.MODE_NORMAL
        }.getOrElse {
            AppLogger.w(TAG, "Could not read the audio mode: ${it.message}")
            AudioManager.MODE_NORMAL
        }
        return !CallInProgressGate.mayInstall(telephony, voip) || AfterCallPolicy.isCallAudioMode(mode)
    }

    /** Whether the last LIST got an answer from the copier (a reply without a listing) rather than none. */
    private var lastListAnswered = false

    /** Asks [copier] to list the Drive folder; returns the listing or the reason it could not. */
    private suspend fun tryList(copier: DriveCopier, driveFolderUri: android.net.Uri): Pair<DriveCopyProtocol.Listing?, SafeLine> {
        val started = SystemClock.elapsedRealtime()
        val outcome = copier.call(DriveCopyProtocol.MSG_LIST, DriveCopyProtocol.listRequest(driveFolderUri), CloudCopyPolicy.LIST_TIMEOUT_MS)
        val ms = SystemClock.elapsedRealtime() - started
        lastListAnswered = outcome is DriveCopyClient.Outcome.Reply
        return when (outcome) {
            is DriveCopyClient.Outcome.Reply -> {
                val (listing, why) = DriveCopyProtocol.readListingWithReason(outcome.data)
                if (listing != null) {
                    val viaFile = outcome.data.getString(DriveCopyProtocol.K_LIST_FILE) != null
                    journal(
                        SafeLine.of(
                            DriveLines.SWEEP_LIST_READ, Arg.count(listing.names.size), DriveLogArgs.where(copier),
                            DriveLogArgs.word(if (viaFile) DriveLines.W_THROUGH_A_FILE else DriveLines.W_EMPTY), Arg.ms(ms),
                        ),
                    )
                    listing to SafeLine.of(DriveLines.W_EMPTY)
                } else null to SafeLine.of(
                    DriveLines.SWEEP_LIST_NO_LISTING, DriveLogArgs.where(copier),
                    why?.let { DriveLogArgs.listingWhy(it) } ?: DriveLogArgs.word(DriveLines.W_NO_REASON_IN_REPLY), Arg.ms(ms),
                )
            }
            // Died, timed out (and Stopped, which a LIST never obeys): the client's own words for why.
            else -> null to SafeLine.of(
                DriveLines.SWEEP_LIST_NO_ANSWER, DriveLogArgs.where(copier),
                (copier as? DriveCopyClient)?.let { c -> c.lastFailureLine?.let { Arg.line(it) } ?: DriveLogArgs.word(DriveLines.W_EMPTY) }
                    ?: DriveLogArgs.word(DriveLines.W_IT_DIED_OR_FAILED),
                Arg.ms(ms),
            )
        }
    }

    private suspend fun sweep(
        openCopier: () -> DriveCopier,
        target: StorageTarget,
        sourceDir: DocumentFile,
        driveFolderUri: android.net.Uri,
        sweepStart: Long,
    ): Result {
        // What Drive already holds (exact name -> its URI and byte length), so a
        // recording that is already up there is never uploaded a second time. One query, in the copier.
        //
        // The URI is kept, not just the length: proving a file is already in Drive is exactly the
        // evidence the catalog needs, and throwing it away is what let a correctly backed-up
        // recording go on looking unsynced forever. See where `alreadyThere` is used.
        val listOutcome = DriveCopierListing.list(
            openCopier, copierProcess = { DriveDiagnostics.copierProcess(applicationContext) }, inCall = ::isCallInProgress, journal = ::journal,
        ) { tryList(it, driveFolderUri) }
        // Every copier call after the listing is timed into the gap log's in_call_ms (G16 §5.3); outcomes pass through unchanged.
        val copier: DriveCopier = TimedCopier(listOutcome.copier, gap)
        val listed = listOutcome.listing
        if (listed == null) {
            val again = CloudCopyPolicy.shouldRetryListFailure(runAttemptCount)
            val wait = CloudCopyPolicy.SWEEP_BACKOFF_MINUTES * (runAttemptCount + 1)
            AppLogger.w(TAG, "Drive folder cannot be listed by the copier; ${if (again) "retrying later" else "giving up until the next scheduled run"}.")
            val failureList = Arg.list(listOutcome.failures.map { Arg.line(it) }, ListSep.BAR)
            val tail: SafeLine =
                if (again) SafeLine.of(DriveLines.SWEEP_LIST_RETRY, Arg.count(runAttemptCount + 2), Arg.count(CloudCopyPolicy.LIST_FAILURE_MAX_ATTEMPTS), Arg.count(wait.toInt()))
                else SafeLine.of(DriveLines.SWEEP_LIST_LAST_ATTEMPT, Arg.count(runAttemptCount + 1))
            val notStarted: SafeLine = SafeLine.of(
                DriveLines.SWEEP_NOT_STARTED_LIST, Arg.count(listOutcome.failures.size), failureList,
                Arg.line(DriveDiagnostics.copierAlive(applicationContext)), Arg.line(DriveDiagnostics.memory(applicationContext)), Arg.line(tail),
            )
            journal(notStarted)
            if (DriveBackupNotice.isGivingUp(runAttemptCount)) {
                DriveBackupNotice.onGaveUp(
                    applicationContext,
                    if (lastListAnswered) DriveBackupNotice.Reason.FOLDER_UNREADABLE else DriveBackupNotice.Reason.NO_ANSWER,
                    listOutcome.failures.lastOrNull() ?: SafeLine.of(DriveLines.BN_WHY_NONE_RECORDED),
                )
            }
            return if (again) Result.retry() else Result.success()
        }
        DriveBackupNotice.onDriveReached(applicationContext, SafeLine.of(DriveLines.HOW_SWEEP_LISTED), byListing = true)
        // Keyed by the EXACT name, as the after-call copy matches ([DriveCopyHandler.knownDestFrom]): Drive can hold
        // "Call.m4a" and "call.m4a" side by side, and a case-insensitive key handed one recording's document to the
        // other's copy, which deleted it as "truncated" or stamped the wrong recording as backed up.
        val existingInDrive = HashMap<String, DriveCopy>(listed.names.size * 2)
        for (i in listed.names.indices) {
            existingInDrive[listed.names[i]] = DriveCopy(listed.uris[i], listed.sizes[i])
        }
        journal(SafeLine.of(DriveLines.SWEEP_FOLDER_LISTED, Arg.count(listed.names.size), Arg.ms(SystemClock.elapsedRealtime() - sweepStart), DriveLogArgs.where(copier)))

        val deleteLocal = target == StorageTarget.DRIVE
        var copied = 0
        var failures = 0
        // Drive is shown to work in this run: a copy went through (the listing's newer-than-failures proof is added at the end).
        var driveProved = false
        // The newest recording Drive holds, and the newest one that failed this run, by the start time in their names
        // (else the file's own time): an OLD file already in Drive proves nothing about new uploads (review N6).
        var newestFailedAt = 0L
        val newestListedAt = listed.names.maxOfOrNull { startedAtOf(it) ?: 0L } ?: 0L
        var skipped = 0
        var stubs = 0
        var deleted = 0
        var kept = 0
        var unverified = 0
        // First pass: what Drive already has is stamped; the rest is collected and uploaded below, newest first.
        val pending = ArrayList<DriveSweepOrder.Pending<SweepFile>>()
        // Recordings still waiting for a keep-or-delete answer, read once per run. Neither they nor their
        // sidecars go to Drive until the user says keep: copying one they then delete would leave the call
        // in the cloud, and under DRIVE-only the copy would take it off the phone before they had answered.
        // Backup ON: only a call with Delete tapped (or just deleted) is skipped. Drive-only: a held call's phone copy must stay, so it is
        // skipped too (no upload, no delete). Backup OFF: every held call (today's rule). Unreadable: no sweep this run (BabApps #548, M1).
        val noUpload = AfterCallDecisions.noUploadNamesOrNull(applicationContext, AppPreferences(applicationContext).isAfterCallBackupWhileWaiting())
        val deviceKept = if (deleteLocal) AfterCallDecisions.deviceKeptNamesOrNull(applicationContext) else emptySet()
        if (noUpload == null || deviceKept == null) {
            journal(SafeLine.of(DriveLines.SWEEP_NOT_STARTED_HELD_UNREADABLE))
            return Result.success()
        }
        val heldNames = noUpload + deviceKept
        // #539: a call in the trash is never uploaded, stamped or taken off the phone (a stamp would put it back in the library). A
        // trash that cannot be read does not stop backups (review M5, coordinator's policy: uploading is the safe direction): the
        // uploads go ahead as if nothing were trashed, while every stamp, move and phone-copy delete re-reads the trash under the
        // delete lock and stands down while it stays unreadable.
        val trash = com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(applicationContext) ?: run {
            TrashStampGate.unknown(applicationContext, TrashStampGate.Reader.SWEEP)
            com.baba.callvault.data.trash.TrashedKeys.Snapshot.EMPTY
        }
        var trashedSkipped = 0
        // A superseded 2.5.1 original (G02-E2) is not uploaded (and so never taken off the phone in Drive-only mode): it does not play,
        // and its copies go only on the user's "Delete the unplayable original". Unknown means no sweep this run.
        val supersededNames = com.baba.callvault.data.recordings.SupersededOriginals.namesOrNull(applicationContext) ?: run {
            journal(SafeLine.of(DriveLines.SWEEP_NOT_STARTED_SUPERSEDED))
            return Result.success()
        }
        // T5 (G16 §4.2): who put each file here, read once. An unreadable catalog stops the sweep before the walk: nothing is copied or
        // deleted on a guess, and WorkManager's back-off runs it again.
        val ownership = FileOwnership.load(applicationContext) ?: run {
            journal(SafeLine.of(DriveLines.SWEEP_CATALOG_UNREADABLE))
            return Result.retry()
        }
        val prefs = AppPreferences(applicationContext)
        val otherAudioOn = prefs.isBackupOtherAudioEnabled()
        val otherAudioMayLeave = otherAudioOn && prefs.isBackupOtherAudioDriveConfirmed()
        var foreign = 0
        var goneByUser = 0
        // T4 (G16 §4.3): Drive-only device copies listed in Drive with an equal size, and the sightings this listing changes.
        val sweepNow = System.currentTimeMillis()
        val moveSkips = if (deleteLocal) MoveSkips.load(applicationContext, ownership.allRows.toList(), sweepNow) else null
        val moveCandidates = ArrayList<MoveProof.Candidate>()
        val seenSet = ArrayList<String>()
        val seenClear = ArrayList<String>()
        // R44 (BabApps #381): the device folder is read ONCE, name, size, time and type from one cursor, not listFiles() plus about four
        // provider calls per file. A listing that could not be read is UNKNOWN, never an empty folder: nothing is copied or deleted on it.
        val (sourceListing, sourceWhy) = SafHelper.listFolderWithReason(applicationContext, sourceDir.uri)
        if (sourceListing == null) {
            val again = CloudCopyPolicy.shouldRetryListFailure(runAttemptCount)
            journal(SafeLine.of(DriveLines.SWEEP_NOT_STARTED_SOURCE_LISTING, Arg.line(DriveLogArgs.listingWhyLine(sourceWhy)), Arg.line(SafeLine.of(if (again) DriveLines.W_WILL_RETRY else DriveLines.W_GIVING_UP_UNTIL_NEXT))))
            return if (again) Result.retry() else Result.success()
        }
        var perFileReads = 0
        val mergeHeld = com.baba.callvault.data.merge.MergeGuard.heldPredicate(applicationContext) // BabApps #582: a cheap pre-filter only; the lease decides
        for (listed in sourceListing.entries) {
            val name = listed.name
            // A directory is not a recording. A listing with no type at all falls back to the old per-file question (one call).
            if (listed.mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
            if (listed.mime.isNullOrEmpty() && documentOf(listed.uri)?.isFile != true) continue
            // A dot-file is never a recording. The one CallVault itself puts here is Hide Recordings'
            // .nomedia, which the media index fills with the folder path — so it is not empty, and in
            // Drive-only mode this sweep would upload it and delete it from the phone, un-hiding the
            // recordings it was put there to hide. Nor is a staging document (an interrupted copy, or the
            // publish's hidden .<base>.cvpart.<ext>): one shared test (G16 §2.4).
            if (RecordingNames.isNeverARecording(name)) continue
            // Nor is a file the user imported: their own audio, which in DRIVE-only mode this sweep
            // would upload and then delete from the phone. See [CloudCopyPolicy.mayGoToCloud].
            if (!CloudCopyPolicy.mayGoToCloud(name)) continue
            if (AfterCallPolicy.isHeldFile(name, heldNames)) continue
            if (name in supersededNames) continue
            // A call a merge or un-merge holds is neither uploaded nor stamped now; the next sweep sees it again.
            if (mergeHeld(name)) continue
            // A phone copy marked in place in the trash (or its sidecar beside it), by name or by its document.
            if (AfterCallPolicy.isHeldFile(name, trash.names) || trash.holdsDocument(listed.uri)) { trashedSkipped++; continue }

            // A size or time the provider did not give is read for this file alone, as before.
            if (listed.size == null || listed.mtime == null) perFileReads++
            val sourceSize = listed.size ?: runCatching { documentOf(listed.uri)?.length() ?: -1L }.getOrDefault(-1L)
            val sourceModified = listed.mtime ?: runCatching { documentOf(listed.uri)?.lastModified() ?: 0L }.getOrDefault(0L)
            if (sourceSize <= 0L) {
                skipped++
                continue // an empty file means capture never ran; copying it would fake a backup
            }
            val alreadyThere = existingInDrive[name]
            if (alreadyThere == null) {
                val caseOnly = DriveCopyHandler.caseOnlyMatch(existingInDrive.keys, name)
                if (caseOnly != null) {
                    val note: SafeLine = DriveCopyHandler.caseOnlyNote(name, caseOnly)
                    journal(note)
                }
            }
            // Only a length Drive reports as equal counts as "already there". A document listed with length 0
            // (a copy Drive had not settled at the end of the last run) is checked again by the copier below.
            val row = ownership.entryOf(name)
            val listedEqual = alreadyThere != null && CloudCopyPolicy.isVerifiedPresent(alreadyThere.sizeBytes, sourceSize)
            if (row != null && listedEqual && row.driveSeenEqualAt == null) seenSet += name
            if (row != null && !listedEqual && row.driveSeenEqualAt != null) seenClear += name
            if (alreadyThere != null && listedEqual) {
                // Stamp it rather than only skipping the upload. We have just read the Drive folder
                // and established that this recording IS backed up; if the catalog row says
                // otherwise, this is the only place that can ever put it right — every later sweep
                // takes this same branch and would skip again.
                //
                // Without it the health check saw a device copy with no Drive copy, waited out the
                // staleness window and told the user "recordings are not reaching Drive" about
                // recordings sitting safely in Drive. Reported by two users on 2.2.0.
                //
                // deleteLocalAfter = false, and the device file is deliberately left alone. Removing
                // it would fix the catalog AND delete a recording in the same change, on a path that
                // has never deleted anything — too much to do while chasing a wrong notification.
                // Stamping alone is enough: the health check asks for a row with a device copy and
                // NO Drive copy, and this row now has one.
                // The size Drive listed (just checked equal to the device file), never the device's own.
                // #539: re-checked under the delete lock right before the stamp, not only from the run's start snapshot: a call trashed
                // since then keeps its row out of the library (its Drive copy goes to the trash entry); unknown stamps nothing.
                val stamped = TrashStampGate.stampUnlessTrashed(
                    applicationContext, TrashStampGate.Reader.SWEEP, name, alreadyThere.uri, alreadyThere.sizeBytes, 0L, listed.uri,
                ) {
                    RecordingCatalog.markDrive(
                        applicationContext, name, alreadyThere.uri,
                        CloudCopyPolicy.driveSizeToRecord(alreadyThere.sizeBytes), deleteLocalAfter = false, origin = com.baba.callvault.data.recordings.db.RecordingOrigin.DRIVE_SEEN,
                    )
                } == TrashStampGate.Verdict.NOT_TRASHED
                if (!stamped) continue
                // T4 candidates: Drive-only, own (never foreign or UNKNOWN), not a stub, not skipped (M2), not the same file.
                if (moveSkips != null && ownership.classOf(name) == Ownership.OWN && !moveSkips.skips(name) &&
                    CloudCopyPolicy.noAudioStubReason(name, sourceSize) == null && !FolderOverlap.isSameFile(applicationContext, listed.uri, alreadyThere.uri)
                ) {
                    moveCandidates += MoveProof.Candidate(
                        name, listed.uri, sourceSize, sourceModified,
                        alreadyThere.uri, alreadyThere.sizeBytes, row?.driveSeenEqualAt,
                    )
                }
                continue
            }

            // A header-only stub (a call that never connected, N1) holds no audio: copying it would fake a backup. Only
            // AFTER the already-in-Drive branch above, which must still stamp the catalog. Said once per file per process.
            // The reason is one fixed sentence about the size ([CloudCopyPolicy.noAudioStubReason]); the line prints it from its parts.
            CloudCopyPolicy.noAudioStubReason(name, sourceSize)?.let {
                stubs++
                if (loggedSkips.add(name)) journal(SafeLine.of(DriveLines.SWEEP_NOT_COPIED_STUB, Arg.recording(name), Arg.bytes(sourceSize), Arg.bytes(CutOffRescuePolicy.NO_AUDIO_BELOW_BYTES)))
                continue
            }
            // A call whose Drive copy the user deleted is not uploaded again (G16 §4.4, M5a): the same rule as the catch-up's.
            if (ownership.isMarkedDeletedInDrive(name)) { goneByUser++; continue }
            // T5 step 4: a file CallVault did not write goes to Drive only with the user's switch, and is counted either way.
            val owner = ownership.classOf(name)
            if (owner == Ownership.FOREIGN) {
                foreign++
                if (!otherAudioOn) continue
            }
            pending += DriveSweepOrder.Pending(
                name, sourceModified, SweepFile(listed.uri, listed.mime, sourceSize, owner),
            )
        }

        if (perFileReads > 0) journal(SafeLine.of(DriveLines.SWEEP_LISTING_FALLBACK, Arg.count(perFileReads)))
        TrashStampGate.skipped(applicationContext, TrashStampGate.Reader.SWEEP, trashedSkipped)
        AppLogger.i(TAG, "Sweep: ${pending.size} recording(s) to copy to Drive, newest first")
        val total = pending.size
        var done = 0
        var stoppedByUser = false
        RecordingCatalog.updateSightings(applicationContext, seenSet, seenClear, sweepNow)
        // The usage line's "N calls are still on this phone" (G16 §5.1, L3): display only, never read back as a candidate or a proof.
        MovePending.record(applicationContext, moveCandidates.size)
        // The count means "at the last backup run" (the Settings row shows it); stored with this sweep's time.
        prefs.setForeignAudioCount(foreign, System.currentTimeMillis())
        if (total > 0) showProgress(done, total)
        val copyStart = SystemClock.elapsedRealtime()
        journal(SafeLine.of(DriveLines.SWEEP_START, Arg.count(total), Arg.ms(copyStart - sweepStart), Arg.count(existingInDrive.size), Arg.count(skipped), Arg.count(stubs)))
        var stalls = 0
        // BabApps #582 D4: each file's copy, stamp and device delete run under an upload lease, released at the next file or at the end.
        var lease: UploadLeases.Lease? = null
        try { for (entry in DriveSweepOrder.newestFirst(pending)) {
            UploadLeases.release(lease); lease = null
            gap.tick("copy")
            // Between files, and also inside one: the copier call below is abandoned within about half a
            // second of the press, so "Stop for now" no longer waits out a file stuck in the provider.
            if (DriveCopyStop.isRequested()) { stoppedByUser = true; break }
            if (isStopped) break
            val name = entry.name
            val fileUri = entry.item.uri
            val sourceSize = entry.item.sizeBytes
            val mime = entry.item.mime?.takeIf { it.isNotEmpty() } ?: gap.timed { documentOf(fileUri)?.type } ?: DEFAULT_MIME
            val known = existingInDrive[name]
            val staging = existingInDrive[CloudCopyPolicy.stagingNameFor(name)]
            val request = DriveCopyProtocol.Request(
                src = fileUri, folder = driveFolderUri, name = name, mime = mime, sourceSize = sourceSize,
                existing = known?.uri, existingSize = known?.sizeBytes ?: -1L, staging = staging?.uri,
            )
            val fileStart = SystemClock.elapsedRealtime()
            // Looked at again right before the copy: the listing above may be minutes old (a merge or un-merge may have started since).
            lease = UploadLeases.acquire(applicationContext, name, UploadLeases.maxMsFor(sourceSize))
            if (lease == null) { kept++; continue } // held by a merge or un-merge (or unknown): counted as kept, the next sweep sees it
            val outcome = copier.call(
                DriveCopyProtocol.MSG_COPY, DriveCopyProtocol.copyRequest(request), CloudCopyPolicy.fileTimeoutMs(sourceSize),
            )
            val fileMs = SystemClock.elapsedRealtime() - fileStart
            if (outcome is DriveCopyClient.Outcome.Stopped) {
                journal(SafeLine.of(DriveLines.SWEEP_COPY_STOPPED, Arg.recording(name), Arg.bytes(sourceSize), Arg.ms(fileMs)))
                stoppedByUser = true
                break
            }
            val copyResult: SafHelper.CopyResult
            val stepTimes: SafeLine
            var driveSize = -1L
            var driveMtime = -1L
            when (outcome) {
                is DriveCopyClient.Outcome.Reply -> {
                    val reply = DriveCopyProtocol.readCopyReply(outcome.data, name)
                    copyResult = reply.result; stepTimes = reply.steps; driveSize = reply.driveSize; driveMtime = reply.driveMtime; stalls = 0
                }
                else -> {
                    // Timed out or the copier died (Drive's process going away takes it down): leave the file
                    // for the next run and go on with the next one. A staging document it left behind is
                    // cleaned up by that next copy of the same file.
                    val why = if (outcome is DriveCopyClient.Outcome.TimedOut) "no answer within ${CloudCopyPolicy.fileTimeoutMs(sourceSize) / 1000}s" else "the Drive copier process died"
                    copyResult = SafHelper.CopyResult.Failed(why); stepTimes = SafeLine.of(DriveLines.W_EMPTY)
                    stalls++
                }
            }
            journal(SafeLine.of(DriveLines.SWEEP_COPY_RESULT, Arg.recording(name), Arg.bytes(sourceSize), Arg.ms(fileMs), Arg.line(stepTimes), Arg.line(describe(copyResult))))
            val driveUri = when (val result = copyResult) {
                is SafHelper.CopyResult.AlreadyPresent -> result.uri.also { driveProved = true }
                is SafHelper.CopyResult.Copied -> result.uri.also { copied++; driveProved = true }
                is SafHelper.CopyResult.Failed -> {
                    failures++
                    newestFailedAt = maxOf(newestFailedAt, startedAtOf(name) ?: entry.lastModified)
                    AppLogger.w(TAG, "Failed to copy '$name' to Drive (${result.reason}).")
                    null
                }
            }.also {
                done++
                showProgress(done, total)
                // Every tenth file (and the last): one pace line per file would push the sweep's own start
                // and failure lines out of a capped journal on a backlog of thousands.
                if (done % PACE_EVERY == 0 || done == total) {
                    journal(SafeLine.of(DriveLines.SWEEP_PACE, Arg.count(done), Arg.count(total), DriveLogArgs.pace(done, SystemClock.elapsedRealtime() - copyStart)))
                }
            }
            if (driveUri != null) DriveBackupNotice.onDriveReached(applicationContext, SafeLine.of(DriveLines.HOW_SWEEP_COPIED, Arg.recording(name)))
            if (driveUri == null) {
                if (stalls >= CloudCopyPolicy.MAX_CONSECUTIVE_STALLS) {
                    AppLogger.w(TAG, "Drive stopped answering ($stalls files in a row); ending this run, the next one retries.")
                    journal(SafeLine.of(DriveLines.SWEEP_ENDED_EARLY, Arg.count(stalls)))
                    break
                }
                continue
            }

            // Exact-case key (B2, C28) and only the size Drive itself reported (B1, C7).
            existingInDrive[name] = DriveCopy(driveUri, driveSize)
            // #539 F7: every stamp of this upload asks the trash first, under the delete lock. A call moved to the trash while it uploaded
            // gets the document added to its trash entry; then nothing is stamped and its phone copy stays (unknown: the same).
            var notStamped = false
            suspend fun stampDrive(size: Long?, clearLocal: Boolean) {
                if (notStamped) return
                notStamped = TrashStampGate.stampUnlessTrashed(applicationContext, TrashStampGate.Reader.SWEEP, name, driveUri, driveSize, driveMtime, fileUri, lease) {
                    RecordingCatalog.markDrive(applicationContext, name, driveUri, size, clearLocal, origin = com.baba.callvault.data.recordings.db.RecordingOrigin.DRIVE_SEEN, lease = lease)
                } != TrashStampGate.Verdict.NOT_TRASHED
            }
            // The device copy goes only when Drive itself reports a document of the same length, and never
            // when the Drive copy IS the device file (see [FolderOverlap]). Every branch says what it did.
            var deletedLocally = false
            var proofThisFile: CopyProof.Outcome? = null
            val safe = Arg.recording(name)
            // A copy the copier found already there (by name) gets a size only when this run proved it (round 3, R2-H1).
            val foundByName = copyResult is SafHelper.CopyResult.AlreadyPresent
            if (!CloudCopyPolicy.mayDeleteLocal(driveSize, sourceSize)) {
                unverified++
                journal(SafeLine.of(DriveLines.SWEEP_UNVERIFIED, safe, Arg.bytes(driveSize), Arg.bytes(sourceSize)))
            }
            if (deleteLocal) {
                if (!CloudCopyPolicy.mayLeaveThePhone(entry.item.owner, otherAudioMayLeave)) {
                    // T5 step 5 (G16 §4.2): only an own file leaves the phone; a foreign one only with the confirmed switch; UNKNOWN never.
                    kept++
                    journal(SafeLine.of(DriveLines.SWEEP_KEPT_COPIED_ONLY, safe, DriveLogArgs.word(if (entry.item.owner == Ownership.UNKNOWN) DriveLines.SWEEP_WHY_ORIGIN_UNKNOWN else DriveLines.SWEEP_WHY_NOT_RECORDED)))
                } else if (FolderOverlap.isSameFile(applicationContext, fileUri, driveUri)) {
                    kept++
                    journal(SafeLine.of(DriveLines.SWEEP_KEPT_SAME_FILE, safe))
                } else if (!CloudCopyPolicy.mayDeleteLocal(driveSize, sourceSize)) {
                    kept++
                    journal(SafeLine.of(DriveLines.SWEEP_KEPT_NOT_VERIFIED, safe, Arg.bytes(driveSize), Arg.bytes(sourceSize)))
                } else if (!CopyProof.verify(applicationContext, copier, name, fileUri, sourceSize, driveUri, ::journal).also { proofThisFile = it }.verified) {
                    // Q36 (round 3): the phone copy goes only after a proof made in this run, never on the copier's size alone.
                    kept++
                    val proofWhy: Arg = proofThisFile?.let { Arg.line(it.why) } ?: DriveLogArgs.word(DriveLines.W_NOT_RUN)
                    journal(SafeLine.of(DriveLines.SWEEP_KEPT_NO_PROOF, safe, proofWhy))
                } else {
                    // A failed SAF delete leaves the local recording intact, so keep the
                    // catalog pointer to it. Only clear that pointer on confirmed deletion.
                    // Stamp the Drive copy before the device copy goes (review C50); the final stamp below clears the local link.
                    stampDrive(CloudCopyPolicy.driveSizeToRecord(driveSize), clearLocal = false)
                    if (notStamped) {
                        kept++ // in the trash, or the trash unreadable: the gate wrote its own always-on line
                    } else {
                        // No document to delete is "not deleted" (SafHelper.deleteDocument(null) says true): the device copy stays.
                        // R44 (Kotlin review): the listing is one snapshot taken before the uploads, so the length is read again right
                        // here; a file that grew or was replaced since is not the one that was proved and copied, and stays.
                        // Under the delete lock a merge or un-merge takes its claim through, so the call cannot be claimed between the look and the delete.
                        val attempt = com.baba.callvault.data.merge.MergeGuard.unlessHeld(applicationContext, name, com.baba.callvault.data.merge.MergeGuard.Act.DEVICE_DELETE, lease) {
                            val live = documentOf(fileUri)
                            val changed = live == null || gap.timed { live.length() } != sourceSize
                            changed to (!changed && gap.timed { SafHelper.deleteDocument(live, "the device copy of '$name'") })
                        }
                        if (attempt == null) {
                            kept++ // claimed since the upload: the phone copy stays, the always-on line was written by the check
                        } else {
                            val changed = attempt.first
                            deletedLocally = attempt.second
                            if (deletedLocally) deleted++ else kept++
                            journal(when {
                                deletedLocally -> SafeLine.of(DriveLines.SWEEP_DELETED, safe, Arg.bytes(driveSize))
                                changed -> SafeLine.of(DriveLines.SWEEP_KEPT_CHANGED_SINCE_LISTING, safe, Arg.bytes(sourceSize))
                                else -> SafeLine.of(DriveLines.DEVICE_COPY_KEPT_REFUSED, safe)
                            })
                        }
                    }
                }
            }
            // Drive's reported length, or none when it reported none (the UNVERIFIED line above says so): the device
            // size here would let retention take an unconfirmed upload as proof (review C7).
            val sizeToRecord = if (foundByName && proofThisFile?.verified != true) null else CloudCopyPolicy.driveSizeToRecord(driveSize)
            stampDrive(sizeToRecord, CloudCopyPolicy.shouldClearLocalReference(deleteLocal, deletedLocally))
            if (notStamped) continue
            // Strong evidence (Q36, round 4): a VERIFIED proof, or our own fresh upload whose full size Drive reported. Never a listing.
            when {
                proofThisFile?.verified == true -> DriveEvidence.record(applicationContext, name, driveUri, sourceSize, DriveEvidence.PROOF, providerMtime = proofThisFile!!.mtime)
                !foundByName && CloudCopyPolicy.mayDeleteLocal(driveSize, sourceSize) -> DriveEvidence.record(applicationContext, name, driveUri, sourceSize, DriveEvidence.UPLOAD, driveSize, driveMtime)
            }
        } } finally { UploadLeases.release(lease) }

        // T4 after the uploads (M3): new calls reach Drive before old space is reclaimed.
        if (!stoppedByUser && !isStopped && moveCandidates.isNotEmpty()) {
            val proofs = MoveProof(
                applicationContext, copier, now = System::currentTimeMillis, inCall = ::isCallInProgress,
                stopped = { isStopped || DriveCopyStop.isRequested() }, journal = ::journal,
                network = proofNetworkForTest ?: { com.baba.callvault.data.recordings.DrivePresencePass.Network.read(applicationContext) },
                device = proofDeviceForTest ?: MoveProof.RealDevice(applicationContext), tick = gap::tick,
            ).run(moveCandidates) { showChecking() }
            for (gone in proofs.gone) GoneUpload.upload(applicationContext, copier, gone, driveFolderUri, ::journal)
        }
        if (stoppedByUser) {
            AppLogger.i(TAG, "Sweep stopped by the user after $done of $total; the rest goes on the next scheduled run (copied=$copied).")
            journal(SafeLine.of(DriveLines.SWEEP_STOPPED_BY_USER, Arg.count(done), Arg.count(total), Arg.count(copied), Arg.count(failures), Arg.count(deleted), Arg.count(kept)))
            return Result.success()
        }
        if (isStopped) {
            journal(SafeLine.of(DriveLines.SWEEP_INTERRUPTED, Arg.count(done), Arg.count(total), Arg.status(workerStopReason())))
        }
        // Every file went through: the Drive sizes this run listed or got back are stamped, so retention may count
        // what is still unproven as really waiting for Drive (review C7/N3).
        if (!isStopped && done == total) RecordingCatalog.markDriveSizesReconfirmed(applicationContext)
        AppLogger.i(TAG, "Sweep complete (target=$target copied=$copied failures=$failures skipped=$skipped deleteLocal=$deleteLocal).")
        journal(SafeLine.of(DriveLines.SWEEP_COMPLETE, Arg.count(copied), Arg.count(failures), Arg.count(skipped), Arg.count(stubs), Arg.flag(deleteLocal), Arg.count(deleted), Arg.count(kept), Arg.count(unverified), Arg.count(foreign), Arg.count(goneByUser)))
        if (!isStopped) DriveBackupNotice.onCopyRunEnd(applicationContext, driveProved || (failures > 0 && newestListedAt > newestFailedAt), tried = done, failures = failures)
        // A sweep that keeps failing backs off rather than hammering the provider: the next scheduled run
        // picks the stragglers up anyway, so there is nothing to gain from an unbounded retry chain.
        return if (failures > 0 && !CloudCopyPolicy.isLastAttempt(runAttemptCount)) Result.retry() else Result.success()
    }

    /**
     * Shows or updates the "Copying recordings to Drive" notification, which also makes this a long-running
     * job: as a plain background job Android stopped it after ~10 minutes, so a big backlog never finished
     * (Honor BVL-N49, 2026-11-03). Best-effort: a phone that refuses still copies, and whatever a stopped
     * run did not reach is picked up by the next one.
     */
    private suspend fun showProgress(done: Int, total: Int) {
        promotion.promote(
            HeavyWorkNotification.forDriveCopy(applicationContext, done, total, DriveCopyStop.pendingIntent(applicationContext))
        ).onFailure {
            if (done == 0) {
                AppLogger.w(TAG, "Could not show the Drive copy notification: ${it.message}")
                journal(notShownLine(it, NoticeKind.COPY))
            }
        }
    }

    /** The move proofs' foreground notice ("Checking Drive copies"), best-effort (r4 L2). */
    private suspend fun showChecking() {
        promotion.promote(HeavyWorkNotification.forDriveCheck(applicationContext))
            .onFailure { journal(notShownLine(it, NoticeKind.CHECKING)) }
    }

    private fun describe(result: SafHelper.CopyResult): SafeLine = when (result) {
        is SafHelper.CopyResult.Copied -> SafeLine.of(DriveLines.COPY_KIND_COPIED)
        is SafHelper.CopyResult.AlreadyPresent -> SafeLine.of(DriveLines.COPY_KIND_ALREADY)
        is SafHelper.CopyResult.Failed -> SafeLine.of(DriveLines.COPY_KIND_FAILED, DriveLogArgs.copyFailure(result.reason))
    }

    private fun describe(result: Result): SafeLine = when (result) {
        Result.success() -> SafeLine.of(DriveLines.SWEEP_RESULT_SUCCESS)
        Result.retry() -> SafeLine.of(DriveLines.SWEEP_RESULT_RETRY, Arg.count(runAttemptCount + 1))
        else -> SafeLine.of(DriveLines.SWEEP_RESULT_FAILURE)
    }

    /** A recording still to upload: the device document and its byte length. */
    private data class SweepFile(val uri: android.net.Uri, val mime: String?, val sizeBytes: Long, val owner: Ownership)

    /** The document for a listed file, for the calls that need one (a delete, or a per-file read the listing could not answer). */
    private fun documentOf(uri: android.net.Uri): DocumentFile? = DocumentFile.fromSingleUri(applicationContext, uri)

    /** A file already present in the Drive folder: where it is, and how much of it arrived. */
    private data class DriveCopy(val uri: android.net.Uri, val sizeBytes: Long)

    companion object {
        /** Tests only: stands in for the `:drive` copier. Null (the real [DriveCopyClient]) in the app. */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var copierFactory: ((Context) -> DriveCopier)? = null

        /** Tests only: the network and the device side of the move proofs (G16-C T4). Null (the real ones) in the app. */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var proofNetworkForTest: (() -> com.baba.callvault.data.recordings.DrivePresencePass.Network)? = null

        @androidx.annotation.VisibleForTesting
        @Volatile internal var proofDeviceForTest: MoveProof.DeviceSide? = null

        private const val TAG = "CV:SyncSweep"

        /** Which of the sweep's two foreground notices was not shown. */
        internal enum class NoticeKind { COPY, CHECKING }

        /**
         * The line for a notice that was not shown. A deferred start is said as one (round 5, A4), never as a failure to show; either way
         * the sweep goes on without the foreground.
         */
        internal fun notShownLine(failure: Throwable, kind: NoticeKind): SafeLine = when {
            failure is com.baba.callvault.utils.PromotionDeferred -> SafeLine.of(DriveLines.SWEEP_FOREGROUND_DEFERRED, Arg.code(kind), Arg.code(failure.reason))
            kind == NoticeKind.COPY -> SafeLine.of(DriveLines.SWEEP_NOTIFICATION_FAILED, Arg.failure(failure))
            else -> SafeLine.of(DriveLines.SWEEP_CHECKING_NOTIFICATION_FAILED, Arg.failure(failure))
        }

        /** Names already reported as a skipped no-audio stub (N10), so each is journalled once per process. */
        private val loggedSkips: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
        private const val DEFAULT_MIME = "audio/ogg"
        private const val PACE_EVERY = 10
    }
}
