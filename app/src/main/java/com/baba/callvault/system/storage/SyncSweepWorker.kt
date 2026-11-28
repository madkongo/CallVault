/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.storage

import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import android.content.Context
import android.media.AudioManager
import android.telephony.TelephonyManager
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.system.updates.CallInProgressGate
import android.os.SystemClock
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import com.baba.callvault.transcription.HeavyWorkNotification
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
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

    @LegacyAlwaysOnLine
    private fun journal(line: String) = DriveCopyJournal.record(applicationContext, line)

    /** G16 §5.3: this run's gap lines, in the Drive journal beside the copy lines. Observation only. */
    private val gap by lazy { WorkerGapLog("sync", ::journal, WorkerGapLog.PrefsFreezeStore(applicationContext)) }

    override suspend fun doWork(): Result {
        val sweepStart = SystemClock.elapsedRealtime()
        // Before any copier call: a press can only come from this run's own copy notification, which is posted
        // after the listing, so anything set now is an earlier run's press (review C21).
        if (DriveCopyStop.isRequested()) journal("an earlier run's Stop for now was still set; cleared for this run")
        DriveCopyStop.reset()
        DriveNetworkRule.recordStart(applicationContext)
        val prefs = AppPreferences(applicationContext)
        val target = prefs.getStorageTarget()
        val sourceFolderUri = prefs.getRecordingFolderUri()
        val driveFolderUri = prefs.getDriveFolderUri()
        // WorkManager only starts this once its network constraint is met, so reaching this line IS "the
        // constraints were met"; the network is read as well, because "connected" is not "validated".
        journal(
            "sweep begin: attempt ${runAttemptCount + 1}, target=$target, deleteLocal=${target == StorageTarget.DRIVE}, " +
                "constraints met (network CONNECTED required), network: ${DriveDiagnostics.network(applicationContext)}; " +
                "Drive folder ${DriveDiagnostics.uriTag(applicationContext, driveFolderUri)}: ${DriveDiagnostics.permission(applicationContext, driveFolderUri)}; " +
                "device folder ${DriveDiagnostics.uriTag(applicationContext, sourceFolderUri)}: ${DriveDiagnostics.permission(applicationContext, sourceFolderUri)}; " +
                "${DriveDiagnostics.memory(applicationContext)}",
        )
        journal("copier process, last exits: ${DriveDiagnostics.copierExits(applicationContext)}")
        return try {
            val result = run(target, sourceFolderUri, driveFolderUri, sweepStart)
            journal("sweep end: ${describe(result)} after ${SystemClock.elapsedRealtime() - sweepStart}ms")
            com.baba.callvault.utils.runCatchingSuspend { DriveWifiWait.check(applicationContext) } // round 2, M2
            result
        } catch (e: CancellationException) {
            // WorkManager stopped the run (a changed schedule, lost constraint, the system's job limit).
            journal("sweep cancelled after ${SystemClock.elapsedRealtime() - sweepStart}ms: stopReason=${workerStopReason()}, attempt ${runAttemptCount + 1}")
            throw e
        } catch (t: Throwable) {
            val again = CloudCopyPolicy.shouldRetryListFailure(runAttemptCount)
            journal("sweep crashed after ${SystemClock.elapsedRealtime() - sweepStart}ms: ${CallEndLog.failureClass(t)}; ${if (again) "will retry" else "giving up until the next scheduled run"}")
            AppLogger.e(TAG, "Sweep crashed", t)
            if (DriveBackupNotice.isGivingUp(runAttemptCount)) {
                DriveBackupNotice.onGaveUp(
                    applicationContext, DriveBackupNotice.Reason.ERROR, "sweep crashed: ${CallEndLog.failureClass(t)}",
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
            journal("sweep skipped: storage target is LOCAL")
            return Result.success()
        }

        if (sourceFolderUri == null || driveFolderUri == null) {
            AppLogger.w(TAG, "Sweep skipped: source or Drive folder not configured (source=$sourceFolderUri drive=$driveFolderUri).")
            journal("sweep skipped: folder not configured (device folder set=${sourceFolderUri != null}, Drive folder set=${driveFolderUri != null})")
            return Result.success()
        }
        if (FolderOverlap.overlaps(sourceFolderUri, driveFolderUri)) {
            // Copying a folder into itself (or into a folder inside it) only ever finds the recordings
            // themselves, and Drive-only would then delete them. See [FolderOverlap].
            AppLogger.e(TAG, "Sweep skipped: the Drive folder is the recording folder or overlaps it.")
            journal("sweep skipped: the Drive folder is the recording folder or overlaps it")
            return Result.success()
        }
        val sourceDir = DocumentFile.fromTreeUri(applicationContext, sourceFolderUri)
        if (sourceDir == null || !sourceDir.exists()) {
            AppLogger.w(TAG, "Source recording folder inaccessible; nothing to sweep.")
            journal("sweep skipped: the device recording folder is not accessible (document=${sourceDir != null})")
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
    private suspend fun tryList(copier: DriveCopier, driveFolderUri: android.net.Uri): Pair<DriveCopyProtocol.Listing?, String> {
        val started = SystemClock.elapsedRealtime()
        val outcome = copier.call(DriveCopyProtocol.MSG_LIST, DriveCopyProtocol.listRequest(driveFolderUri), CloudCopyPolicy.LIST_TIMEOUT_MS)
        val ms = SystemClock.elapsedRealtime() - started
        lastListAnswered = outcome is DriveCopyClient.Outcome.Reply
        return when (outcome) {
            is DriveCopyClient.Outcome.Reply -> {
                val (listing, why) = DriveCopyProtocol.readListingWithReason(outcome.data)
                if (listing != null) {
                    val viaFile = outcome.data.getString(DriveCopyProtocol.K_LIST_FILE) != null
                    journal("list reply read: ${listing.names.size} entries from ${copier.where}${if (viaFile) " (through a file)" else ""} after ${ms}ms")
                    listing to ""
                } else null to "${copier.where} answered but gave no listing: ${why ?: "no reason in the reply"} (after ${ms}ms)"
            }
            // Died, timed out (and Stopped, which a LIST never obeys): the client's own words for why.
            else -> null to "${copier.where} did not answer: ${(copier as? DriveCopyClient)?.lastFailure ?: "it died or failed"} (after ${ms}ms)"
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
            journal(
                "sweep not started: the copier could not list the Drive folder in ${listOutcome.failures.size} tries " +
                    "(${listOutcome.failures.joinToString(" | ")}); copier process alive=${DriveDiagnostics.copierAlive(applicationContext)}, " +
                    "${DriveDiagnostics.memory(applicationContext)}. " +
                    if (again) "Retry ${runAttemptCount + 2} of ${CloudCopyPolicy.LIST_FAILURE_MAX_ATTEMPTS} in about $wait min."
                    else "Attempt ${runAttemptCount + 1} was the last: waiting for the next scheduled time.",
            )
            if (DriveBackupNotice.isGivingUp(runAttemptCount)) {
                DriveBackupNotice.onGaveUp(
                    applicationContext,
                    if (lastListAnswered) DriveBackupNotice.Reason.FOLDER_UNREADABLE else DriveBackupNotice.Reason.NO_ANSWER,
                    listOutcome.failures.lastOrNull() ?: "no reason recorded",
                )
            }
            return if (again) Result.retry() else Result.success()
        }
        DriveBackupNotice.onDriveReached(applicationContext, "the sweep listed the Drive folder", byListing = true)
        // Keyed by the EXACT name, as the after-call copy matches ([DriveCopyHandler.knownDestFrom]): Drive can hold
        // "Call.m4a" and "call.m4a" side by side, and a case-insensitive key handed one recording's document to the
        // other's copy, which deleted it as "truncated" or stamped the wrong recording as backed up.
        val existingInDrive = HashMap<String, DriveCopy>(listed.names.size * 2)
        for (i in listed.names.indices) {
            existingInDrive[listed.names[i]] = DriveCopy(listed.uris[i], listed.sizes[i])
        }
        journal("drive folder listed: ${listed.names.size} entries in ${SystemClock.elapsedRealtime() - sweepStart}ms (incl. start-up), via ${copier.where}")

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
        val heldNames = AfterCallDecisions.pendingNames(applicationContext)
        // A superseded 2.5.1 original (G02-E2) is not uploaded (and so never taken off the phone in Drive-only mode): it does not play,
        // and its copies go only on the user's "Delete the unplayable original". Unknown means no sweep this run.
        val supersededNames = com.baba.callvault.data.recordings.SupersededOriginals.namesOrNull(applicationContext) ?: run {
            journal("sweep not started: the superseded originals could not be read; tried at the next run")
            return Result.success()
        }
        // T5 (G16 §4.2): who put each file here, read once. An unreadable catalog stops the sweep before the walk: nothing is copied or
        // deleted on a guess, and WorkManager's back-off runs it again.
        val ownership = FileOwnership.load(applicationContext) ?: run {
            journal("sweep: catalog unreadable; nothing copied, retried")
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
        for (file in sourceDir.listFiles()) {
            val name = file.name ?: continue
            if (!file.isFile) continue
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

            val sourceSize = runCatching { file.length() }.getOrDefault(-1L)
            if (sourceSize <= 0L) {
                skipped++
                continue // an empty file means capture never ran; copying it would fake a backup
            }
            val alreadyThere = existingInDrive[name]
            if (alreadyThere == null) {
                DriveCopyHandler.caseOnlyMatch(existingInDrive.keys, name)?.let { journal(DriveCopyHandler.caseOnlyNote(name, it)) }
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
                RecordingCatalog.markDrive(
                    applicationContext, name, alreadyThere.uri,
                    CloudCopyPolicy.driveSizeToRecord(alreadyThere.sizeBytes), deleteLocalAfter = false, origin = com.baba.callvault.data.recordings.db.RecordingOrigin.DRIVE_SEEN,
                )
                // T4 candidates: Drive-only, own (never foreign or UNKNOWN), not a stub, not skipped (M2), not the same file.
                if (moveSkips != null && ownership.classOf(name) == Ownership.OWN && !moveSkips.skips(name) &&
                    CloudCopyPolicy.noAudioStubReason(name, sourceSize) == null && !FolderOverlap.isSameFile(applicationContext, file.uri, alreadyThere.uri)
                ) {
                    moveCandidates += MoveProof.Candidate(
                        name, file.uri, sourceSize, com.baba.callvault.utils.runCatchingSuspend { file.lastModified() }.getOrDefault(0L),
                        alreadyThere.uri, alreadyThere.sizeBytes, row?.driveSeenEqualAt,
                    )
                }
                continue
            }

            // A header-only stub (a call that never connected, N1) holds no audio: copying it would fake a backup. Only
            // AFTER the already-in-Drive branch above, which must still stamp the catalog. Said once per file per process.
            CloudCopyPolicy.noAudioStubReason(name, sourceSize)?.let { why ->
                stubs++
                if (loggedSkips.add(name)) journal("not copied to Drive: ${CallEndLog.safeName(name)} $why")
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
                name, runCatching { file.lastModified() }.getOrDefault(0L), SweepFile(file, sourceSize, owner),
            )
        }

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
        journal("sweep start: $total to copy, ready after ${copyStart - sweepStart}ms (Drive folder holds ${existingInDrive.size}), skipped $skipped empty and $stubs no-audio stub(s), copying in the :drive process")
        var stalls = 0
        for (entry in DriveSweepOrder.newestFirst(pending)) {
            gap.tick("copy")
            // Between files, and also inside one: the copier call below is abandoned within about half a
            // second of the press, so "Stop for now" no longer waits out a file stuck in the provider.
            if (DriveCopyStop.isRequested()) { stoppedByUser = true; break }
            if (isStopped) break
            val name = entry.name
            val file = entry.item.file
            val sourceSize = entry.item.sizeBytes
            val mime = gap.timed { file.type } ?: DEFAULT_MIME
            val known = existingInDrive[name]
            val staging = existingInDrive[CloudCopyPolicy.stagingNameFor(name)]
            val request = DriveCopyProtocol.Request(
                src = file.uri, folder = driveFolderUri, name = name, mime = mime, sourceSize = sourceSize,
                existing = known?.uri, existingSize = known?.sizeBytes ?: -1L, staging = staging?.uri,
            )
            val fileStart = SystemClock.elapsedRealtime()
            val outcome = copier.call(
                DriveCopyProtocol.MSG_COPY, DriveCopyProtocol.copyRequest(request), CloudCopyPolicy.fileTimeoutMs(sourceSize),
            )
            val fileMs = SystemClock.elapsedRealtime() - fileStart
            if (outcome is DriveCopyClient.Outcome.Stopped) {
                journal("copy ${CallEndLog.safeName(name)} ${sourceSize}B stopped by the user after ${fileMs}ms; left for the next run")
                stoppedByUser = true
                break
            }
            val copyResult: SafHelper.CopyResult
            val stepTimes: String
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
                    copyResult = SafHelper.CopyResult.Failed(why); stepTimes = ""
                    stalls++
                }
            }
            journal("copy ${CallEndLog.safeName(name)} ${sourceSize}B total=${fileMs}ms $stepTimes -> ${describe(copyResult)}")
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
                    journal("pace $done of $total, ${DriveCopyJournal.pace(done, SystemClock.elapsedRealtime() - copyStart)} files/min")
                }
            }
            if (driveUri != null) DriveBackupNotice.onDriveReached(applicationContext, "'${CallEndLog.safeName(name)}' was copied by the sweep")
            if (driveUri == null) {
                if (stalls >= CloudCopyPolicy.MAX_CONSECUTIVE_STALLS) {
                    AppLogger.w(TAG, "Drive stopped answering ($stalls files in a row); ending this run, the next one retries.")
                    journal("sweep ended early: $stalls files in a row got no answer from Drive")
                    break
                }
                continue
            }

            // Exact-case key (B2, C28) and only the size Drive itself reported (B1, C7).
            existingInDrive[name] = DriveCopy(driveUri, driveSize)
            // The device copy goes only when Drive itself reports a document of the same length, and never
            // when the Drive copy IS the device file (see [FolderOverlap]). Every branch says what it did.
            var deletedLocally = false
            var proofThisFile: CopyProof.Outcome? = null
            val safe = CallEndLog.safeName(name)
            // A copy the copier found already there (by name) gets a size only when this run proved it (round 3, R2-H1).
            val foundByName = copyResult is SafHelper.CopyResult.AlreadyPresent
            if (!CloudCopyPolicy.mayDeleteLocal(driveSize, sourceSize)) {
                unverified++
                journal("copy of $safe UNVERIFIED: Drive reports $driveSize bytes, the device file is $sourceSize; the device copy is not deleted on this evidence and the next sweep checks it again")
            }
            if (deleteLocal) {
                if (!CloudCopyPolicy.mayLeaveThePhone(entry.item.owner, otherAudioMayLeave)) {
                    // T5 step 5 (G16 §4.2): only an own file leaves the phone; a foreign one only with the confirmed switch; UNKNOWN never.
                    kept++
                    journal("device copy of $safe KEPT: ${if (entry.item.owner == Ownership.UNKNOWN) "its origin is unknown" else "not recorded by CallVault, and removing it from the phone is not confirmed"}; copied only")
                } else if (FolderOverlap.isSameFile(applicationContext, file.uri, driveUri)) {
                    kept++
                    journal("device copy of $safe KEPT: the Drive copy is the same file as the device file (or could not be told apart from it)")
                } else if (!CloudCopyPolicy.mayDeleteLocal(driveSize, sourceSize)) {
                    kept++
                    journal("device copy of $safe KEPT: Drive reports $driveSize bytes, the device file is $sourceSize (not verified)")
                } else if (!CopyProof.verify(applicationContext, copier, name, file.uri, sourceSize, driveUri, ::journal).also { proofThisFile = it }.verified) {
                    // Q36 (round 3): the phone copy goes only after a proof made in this run, never on the copier's size alone.
                    kept++
                    journal("device copy of $safe KEPT: no proof in this run (${proofThisFile?.why}); the move proof decides later")
                } else {
                    // A failed SAF delete leaves the local recording intact, so keep the
                    // catalog pointer to it. Only clear that pointer on confirmed deletion.
                    // Stamp the Drive copy before the device copy goes (review C50); the final stamp below clears the local link.
                    RecordingCatalog.markDrive(applicationContext, name, driveUri, CloudCopyPolicy.driveSizeToRecord(driveSize), deleteLocalAfter = false, origin = com.baba.callvault.data.recordings.db.RecordingOrigin.DRIVE_SEEN)
                    deletedLocally = gap.timed { SafHelper.deleteDocument(file, "the device copy of '$name'") }
                    if (deletedLocally) deleted++ else kept++
                    journal("device copy of $safe ${if (deletedLocally) "DELETED after Drive reported $driveSize bytes" else "KEPT: the provider refused the delete"}")
                }
            }
            // Drive's reported length, or none when it reported none (the UNVERIFIED line above says so): the device
            // size here would let retention take an unconfirmed upload as proof (review C7).
            val sizeToRecord = if (foundByName && proofThisFile?.verified != true) null else CloudCopyPolicy.driveSizeToRecord(driveSize)
            RecordingCatalog.markDrive(applicationContext, name, driveUri, sizeToRecord,
                CloudCopyPolicy.shouldClearLocalReference(deleteLocal, deletedLocally), origin = com.baba.callvault.data.recordings.db.RecordingOrigin.DRIVE_SEEN)
            // Strong evidence (Q36, round 4): a VERIFIED proof, or our own fresh upload whose full size Drive reported. Never a listing.
            when {
                proofThisFile?.verified == true -> DriveEvidence.record(applicationContext, name, driveUri, sourceSize, DriveEvidence.PROOF, providerMtime = proofThisFile!!.mtime)
                !foundByName && CloudCopyPolicy.mayDeleteLocal(driveSize, sourceSize) -> DriveEvidence.record(applicationContext, name, driveUri, sourceSize, DriveEvidence.UPLOAD, driveSize, driveMtime)
            }
        }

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
            journal("sweep stopped by the user after $done of $total (copied=$copied failures=$failures deleted=$deleted kept=$kept)")
            return Result.success()
        }
        if (isStopped) {
            journal("sweep interrupted: WorkManager asked it to stop after $done of $total (stopReason=${workerStopReason()})")
        }
        // Every file went through: the Drive sizes this run listed or got back are stamped, so retention may count
        // what is still unproven as really waiting for Drive (review C7/N3).
        if (!isStopped && done == total) RecordingCatalog.markDriveSizesReconfirmed(applicationContext)
        AppLogger.i(TAG, "Sweep complete (target=$target copied=$copied failures=$failures skipped=$skipped deleteLocal=$deleteLocal).")
        journal("sweep complete: copied=$copied failures=$failures skipped=$skipped stubs=$stubs deleteLocal=$deleteLocal deleted=$deleted kept=$kept unverified=$unverified foreign=$foreign gone_by_user=$goneByUser")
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
        runCatching {
            setForeground(
                HeavyWorkNotification.forDriveCopy(applicationContext, done, total, DriveCopyStop.pendingIntent(applicationContext))
            )
        }.onFailure {
            if (done == 0) {
                AppLogger.w(TAG, "Could not show the Drive copy notification: ${it.message}")
                journal("copy notification could not be shown: ${CallEndLog.failureClass(it)}")
            }
        }
    }

    /** The move proofs' foreground notice ("Checking Drive copies"), best-effort (r4 L2). */
    private suspend fun showChecking() {
        com.baba.callvault.utils.runCatchingSuspend { setForeground(HeavyWorkNotification.forDriveCheck(applicationContext)) }
            .onFailure { journal("checking notification could not be shown: ${CallEndLog.failureClass(it)}") }
    }

    private fun describe(result: SafHelper.CopyResult): String = when (result) {
        is SafHelper.CopyResult.Copied -> "copied"
        is SafHelper.CopyResult.AlreadyPresent -> "already there"
        is SafHelper.CopyResult.Failed -> "FAILED (${result.reason})"
    }

    private fun describe(result: Result): String = when (result) {
        Result.success() -> "result=success"
        Result.retry() -> "result=retry (attempt ${runAttemptCount + 1})"
        else -> "result=failure"
    }

    /** A recording still to upload: the device document and its byte length. */
    private data class SweepFile(val file: DocumentFile, val sizeBytes: Long, val owner: Ownership)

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

        /** Names already reported as a skipped no-audio stub (N10), so each is journalled once per process. */
        private val loggedSkips: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
        private const val DEFAULT_MIME = "audio/ogg"
        private const val PACE_EVERY = 10
    }
}
