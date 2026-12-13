/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.system.storage

import android.content.Context
import android.app.usage.UsageStatsManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.telephony.TelephonyManager
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.health.CallLogReader
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.health.AppStopHistory
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.data.health.CallLogEntry
import com.baba.callvault.services.recording.OrphanRecorderSession
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines
import java.io.File
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.TimeUnit

/**
 * Saves the part of a call that was recorded before the phone killed CallVault (backlog #4 + #5).
 *
 * A recording is staged in private storage and published only when the call ends. If the app process dies
 * mid-call, the publish never happens: a tester's OnePlus killed CallVault 13 minutes into a call on
 * 2026-09-28 and the audio sat where he could not reach it, with no word that anything was lost.
 *
 * Runs [DELAY_MS] after the app starts and after every call ends — the app can be restarted *during* the
 * call it lost, so a start-up check alone would see the file still in use and skip it for good.
 * [CutOffRescuePolicy] decides; this only does the file work. It never deletes a file that holds audio:
 * a failed publish leaves the staged file where it is, for the next run.
 */
class CutOffRescueWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        inputData.getString(KEY_OBSERVE_NAME)?.let { return retryObserve(it) }
        val result = rescueRun()
        // Round 2 (M1): the staging leftovers AFTER the rescue loop, with their own budget: a hung provider never delays a cut-off.
        sweepStagingLeftovers(applicationContext)
        return result
    }

    private suspend fun rescueRun(): Result {
        val requestedPath = inputData.getString(KEY_CONFIRMED_FILE)
        // Only a request made by scheduleConfirmed carries KEY_ATTEMPT. The ordinary quiet-wait request does not, and must
        // never restart the 15 s chain (that made an endless cycle through a long next call).
        val confirmedRun = inputData.keyValueMap.containsKey(KEY_ATTEMPT)
        val attempt = inputData.getInt(KEY_ATTEMPT, 0)
        // N37: an app idle in the rare or restricted bucket can lose network, loopback included. Say which bucket the
        // job ran in, so a report of a rescue that could not reach the recorder host can be read against it.
        logStandbyBucket(applicationContext)
        // First: a recorder still recording for a process that is gone keeps its file "in use" for ever, so
        // nothing here could ever save it (C2). Stopped when its call is over; kept when it may be live (Q25).
        runCatching { com.baba.callvault.services.recording.OrphanRecorderSession.settle(applicationContext, settleTrigger(inputData.getBoolean(KEY_CALL_END_CHECK, false))) }
            .onFailure { AppLogger.e(TAG, SafeLine.of(RescueLines.CUTOFF_ORPHAN_CHECK_FAILED, Arg.failure(it)).render(), it) }
        sweepStaleTemps(applicationContext)
        val dir = SafHelper.stagingDirOrNull(applicationContext) ?: return Result.success()
        val files = dir.listFiles().orEmpty()
        // A note whose recording is gone was left by a normal finish (callers delete only the staged file).
        // Except one that names a waiting file with no readable note (G16 T1 row 8): the waiting publisher recovers its name from it.
        files.filter { it.name.endsWith(StagingNote.SUFFIX) && !File(dir, it.name.removeSuffix(StagingNote.SUFFIX)).exists() }
            .filterNot { namesNotelessWaiting(applicationContext, it) }
            .forEach { runCatching { it.delete() } }
        // A note write cut short by a kill leaves its temp; a live write lasts milliseconds, so a minute-old one is stray.
        files.filter { StagingNote.isStrayNoteTemp(it) && System.currentTimeMillis() - it.lastModified() > STRAY_NOTE_TEMP_MS }
            .forEach { runCatching { it.delete() } }
        val staged = files.filter { SafHelper.isStagedRecording(it) }
        if (requestedPath != null && staged.none { sameFile(it, requestedPath) }) {
            RescueLog.record(applicationContext, SafeLine.of(RescueLines.CUTOFF_INSTANT_NOT_STAGED, Arg.recording(File(requestedPath).name)))
        }
        if (staged.isEmpty()) {
            clearBusy(applicationContext)
            return Result.success()
        }
        val callActive = isCallActive()
        val sweepNow = System.currentTimeMillis()
        stagedLines.retain(staged.map { it.name }.toSet())
        staged.forEach { file ->
            if (stagedLines.shouldLog(file.name, file.length())) {
                RescueLog.record(
                    applicationContext,
                    CutOffRescuePolicy.stagedFileLine(file.name, file.length(), sweepNow - file.lastModified(), StagingNote.fileFor(file).exists()),
                )
            }
        }
        var waiting = false
        var markedWaiting = false
        var waitingForCall = false
        staged.forEach { file ->
            val result = rescue(file, callActive, logDeferral = confirmedRun && attempt == 0)
            if (result.decision == RescueDecision.WAIT) {
                if (result.marked) markedWaiting = true else waiting = true
                if (callActive) waitingForCall = true
            }
            // Outside the lock: the library entry, Drive copy and transcription may be slow and need no exclusion.
            result.published?.let { p -> afterPublished(applicationContext, p.fileName, p.uri, p.mimeType, p.bytes, p.startedAt, p.cutAt, p.savedInFull, p.ranOnSeconds, p.appCall, p.crashed, p.savedMillis) }
        }
        // A "call up" that never ends (a stuck audio mode) must not wake the phone every two minutes for ever: after an
        // hour the ordinary request backs off to 30 minutes, until the next call end (schedule()) resets it.
        val delayMs = busyDelay(applicationContext, waitingForCall)
        // Something may still be in use; look again once it has had time to go quiet.
        if (waiting) requeueQuiet(applicationContext, delayMs)
        if (markedWaiting) {
            when {
                !confirmedRun -> requeueQuiet(applicationContext, delayMs) // an ordinary run only ever queues the ordinary request
                CutOffRescuePolicy.handOverToQuietWait(attempt) -> {
                    RescueLog.record(applicationContext, SafeLine.of(RescueLines.CUTOFF_BUSY_HANDOVER, Arg.count(attempt + 1)))
                    requeueQuiet(applicationContext, delayMs)
                }
                else -> scheduleConfirmed(applicationContext, null, attempt + 1)
            }
        }
        return Result.success()
    }

    /** A saved-in-full call whose call-log entry was not there yet (log lag): look again, bounded. */
    private fun retryObserve(name: String): Result {
        val started = inputData.getLong(KEY_OBSERVE_STARTED, -1L).takeIf { it >= 0 }
        val cutAt = inputData.getLong(KEY_OBSERVE_CUT, 0L)
        val attempt = inputData.getInt(KEY_ATTEMPT, 1)
        val call = runCatching { matchCall(applicationContext, started, cutAt, completeCall = true) }.getOrNull()
        if (call != null) {
            runCatching { SetupHealthStore(applicationContext).recordSavedInFull(call.startedAt, call.startedAt + call.durationSeconds * 1_000L) }
            RescueLog.record(applicationContext, SafeLine.of(RescueLines.CUTOFF_OBSERVED, Arg.recording(name), Arg.count(attempt)))
        } else if (attempt < OBSERVE_MAX_ATTEMPTS) {
            scheduleObserve(applicationContext, name, started, cutAt, attempt + 1)
        } else {
            RescueLog.record(applicationContext, SafeLine.of(RescueLines.CUTOFF_OBSERVE_GAVE_UP, Arg.recording(name), Arg.count(attempt)))
        }
        return Result.success()
    }

    private fun namesNotelessWaiting(context: Context, note: File): Boolean = runCatching {
        val target = StagingNote.fields(note.readText())[WaitingRecovery.KEY_MOVED_TO] ?: return@runCatching false
        val waiting = WaitingRecordings.dirOrNull(context)?.let { File(it, target) } ?: return@runCatching false
        waiting.isFile && WaitingNote.read(waiting) == null
    }.getOrDefault(true) // unreadable: keep it, a note costs nothing

    private fun sameFile(file: File, path: String): Boolean =
        runCatching { file.canonicalPath == File(path).canonicalPath }.getOrDefault(file.absolutePath == path)

    private class Published(
        val fileName: String, val uri: Uri, val mimeType: String, val bytes: Long, val startedAt: Long?, val cutAt: Long, val savedInFull: Boolean,
        val ranOnSeconds: Int = 0, val appCall: Boolean = false, val crashed: Boolean = false, val savedMillis: Long = 0L,
    )

    private class RescueResult(val decision: RescueDecision, val marked: Boolean, val published: Published? = null)

    /**
     * Check, publish and delete of one file, one run at a time: the instant request and the quiet-wait one may run side
     * by side and the same file must never be published twice. Only this step is locked, never the hand-offs.
     */
    private suspend fun rescue(file: File, callActive: Boolean, logDeferral: Boolean): RescueResult {
        if (!runLock.tryLock()) {
            RescueLog.record(applicationContext, SafeLine.of(RescueLines.CUTOFF_WAIT_OTHER_RUN, Arg.recording(file.name)))
            runLock.lock()
        }
        try {
            return rescueLocked(file, callActive, logDeferral)
        } finally {
            runLock.unlock()
        }
    }

    private suspend fun rescueLocked(file: File, callActive: Boolean, logDeferral: Boolean): RescueResult {
        if (!file.exists()) return RescueResult(RescueDecision.DISCARD_EMPTY, marked = false) // published by the other run
        val noteFile = StagingNote.fileFor(file)
        val note = noteFile.takeIf { it.exists() }?.let { runCatching { StagingNote.decode(it.readText()) }.getOrNull() }
        val marked = note != null && note.orphanStop != OrphanStop.NONE
        val owned = LiveStagingFiles.isLive(file)
        val ageMs = System.currentTimeMillis() - file.lastModified()
        val decision = CutOffRescuePolicy.decide(
            hasNote = note != null,
            sizeBytes = file.length(),
            ageMs = ageMs,
            callActive = callActive,
            ownedByLiveRecording = owned,
            confirmedStopped = marked,
        )
        var published: Published? = null
        when (decision) {
            RescueDecision.WAIT -> {
                AppLogger.d(
                    TAG,
                    SafeLine.of(if (owned) RescueLines.CUTOFF_LEAVE_OWNED else RescueLines.CUTOFF_LEAVE_IN_USE, Arg.recording(file.name)).render(),
                )
                // Once per confirmed chain, and once more when "a call is up" first becomes the reason: every re-check
                // logging it would push a live call's lines out of the log.
                val firstCallReason = marked && callActive && !owned && !logDeferral && markCallDeferralLogged(applicationContext)
                if (marked && (logDeferral || firstCallReason)) RescueLog.record(
                    applicationContext,
                    when {
                        owned -> SafeLine.of(RescueLines.CUTOFF_DEFERRED_OWNED, Arg.recording(file.name))
                        callActive -> SafeLine.of(RescueLines.CUTOFF_DEFERRED_CALL, Arg.recording(file.name))
                        else -> SafeLine.of(
                            RescueLines.CUTOFF_DEFERRED_QUIET, Arg.recording(file.name),
                            Arg.seconds(CutOffRescuePolicy.CONFIRMED_QUIET_MS / 1000), Arg.seconds(ageMs / 1000),
                        )
                    },
                )
            }
            RescueDecision.DISCARD_EMPTY -> {
                AppLogger.i(TAG, SafeLine.of(RescueLines.CUTOFF_EMPTY_REMOVING, Arg.recording(file.name)).render())
                RescueLog.record(
                    applicationContext,
                    SafeLine.of(
                        RescueLines.CUTOFF_NO_AUDIO, Arg.recording(file.name), Arg.bytes(file.length()),
                        Arg.bytes(CutOffRescuePolicy.NO_AUDIO_BELOW_BYTES.toLong()),
                    ),
                )
                runCatching { file.delete(); noteFile.delete() }
            }
            RescueDecision.SAVE_NAMED -> note?.let {
                published = publish(file, noteFile, it, savedInFull = it.orphanStop == OrphanStop.CALL_ENDED)
            }
            // No note beside it: we cannot tell an interrupted recording from a normally-finished call's
            // orphaned temp, so we say nothing and touch nothing. Left in place (may hold old-build audio).
            RescueDecision.LEAVE_UNATTRIBUTED ->
                AppLogger.d(TAG, SafeLine.of(RescueLines.CUTOFF_NO_NOTE_LEAVING, Arg.recording(file.name)).render())
        }
        return RescueResult(decision, marked, published)
    }

    /** Publishes [file] and removes it; null when it did not reach the folder (kept, or moved into waiting storage). */
    private suspend fun publish(file: File, noteFile: File, note: StagingNote, savedInFull: Boolean): Published? {
        val bytes = file.length()
        val fileName = note.fileName
        // Read before publishing: publishing moves the file. Both are for the notice's wording (BabApps item 104). A call
        // saved in full lost nothing, so it is never a crash.
        val savedMillis = if (savedInFull) 0L else savedLengthMillis(file)
        val crashed = !savedInFull &&
            CutOffRescuePolicy.causeFor(AppStopHistory.exitRecords(applicationContext), file.lastModified()) == CutOffRescuePolicy.CutOffCause.CRASH
        // Round 3 (B2-1): only a file that plays is published. One that does not (a trailer never written) is moved ONCE, with its
        // journal, into waiting storage as unfinished and queued for the serial repair worker (G02-E §5b.1): never published here, never
        // deleted. No notice now: the repair's own outcome says what happened (repaired, kept for a check, or could not be repaired).
        if (!com.baba.callvault.services.recording.PlayableFile.check(file)) {
            val kept = WaitingRecordings.adopt(
                applicationContext, file, fileName, note.mimeType, WaitingRecordings.Kind.CUT_OFF, finished = false, live = false,
                why = SafeLine.of(RescueLines.WAITING_WHY_NOT_PLAYABLE), durable = true,
            )
            RescueLog.record(
                applicationContext,
                SafeLine.of(if (kept != null) RescueLines.CUTOFF_NOT_PLAYABLE_MOVED else RescueLines.CUTOFF_NOT_PLAYABLE_KEPT, Arg.recording(file.name)),
            )
            if (kept != null) com.baba.callvault.system.storage.repair.CutOffRepairWorker.enqueue(applicationContext, kept)
            return null
        }
        val uri = publishStaged(applicationContext, note.folderUri.toUri(), fileName, note.mimeType, file)
        if (uri == null) {
            // Review 2026-11-20: retrying the folder its note names for ever is what kept a call from a lost folder out
            // of reach. Moved into waiting storage instead, it is saved into whichever folder is usable later, counted on
            // Home and in the alert. If the move fails it stays here for the next try, as before. The note, with its
            // saved-in-full mark, moves along (WaitingRecordings.adopt copies it).
            if (WaitingRecordings.adopt(applicationContext, file, fileName, note.mimeType, WaitingRecordings.Kind.CUT_OFF, finished = true, durable = true) != null) {
                AppLogger.w(TAG, SafeLine.of(RescueLines.CUTOFF_SAVE_FAILED_MOVED, Arg.recording(file.name), Arg.recording(fileName)).render())
                return null
            }
            AppLogger.e(TAG, SafeLine.of(RescueLines.CUTOFF_SAVE_FAILED_KEPT, Arg.recording(file.name), Arg.recording(fileName)).render())
            return null
        }
        AppLogger.w(
            TAG,
            SafeLine.of(
                if (crashed) RescueLines.CUTOFF_SAVED_CRASHED else RescueLines.CUTOFF_SAVED_CLOSED,
                Arg.recording(fileName), Arg.bytes(bytes), Arg.ms(savedMillis), Arg.uri(uri.toString()),
            ).render(),
        )
        val cutAt = file.lastModified()
        runCatching { file.delete(); noteFile.delete() }
        return Published(fileName, uri, note.mimeType, bytes, note.startedAtMillis, cutAt, savedInFull, note.ranOnSeconds, note.appCall, crashed, savedMillis)
    }

    /** How much audio the staged file holds, or 0 when it cannot be read (shown as unknown). */
    private fun savedLengthMillis(file: File): Long = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(file.path)
            r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } finally {
            runCatching { r.release() }
        }
    }.getOrDefault(0L)

    private fun isCallActive(): Boolean = runCatching {
        val mode = applicationContext.getSystemService(AudioManager::class.java)?.mode
        val inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        val carrier = applicationContext.getSystemService(TelephonyManager::class.java)?.callState
        inCall || carrier == TelephonyManager.CALL_STATE_OFFHOOK
    }.getOrDefault(true) // unknown reads as "in a call": waiting costs nothing, touching a live file could

    companion object {
        private const val TAG = "CV:CutOffRescue"
        private const val STRAY_NOTE_TEMP_MS = 60_000L

        /** Which staged files this process has already described in the always-on log. */
        private val stagedLines = CutOffRescuePolicy.StagedLineGate()

        /** The phone steps of the one after-save step (G16 §2.1). A seam for tests. */
        internal val defaultStepsFor: (Context) -> SavedCallSteps.Steps = { SavedCallSteps.PhoneSteps(it) }
        internal var stepsFor: (Context) -> SavedCallSteps.Steps = defaultStepsFor

        /**
         * Everything that follows a successful publish. Into the library (Home's list follows the catalog live), into
         * the health card (the call this belongs to is no longer "not recorded", it was cut off), and then the hand-offs
         * every other saved call gets: without them a rescued recording in Drive mode was never copied and was later
         * aged out as the only copy, and never transcribed (review C46). All of it is [SavedCallSteps.afterSaved] (G16 §2.1, N2-028),
         * each step on its own, the Drive route last, one always-on line with the safe name; a failure never undoes the save.
         *
         * [catalogued]: the caller wrote the library entry itself (G02-E's repair publish, with its own origin), so there is no
         * second upsert here (L1).
         */
        internal suspend fun afterPublished(
            context: Context, fileName: String, uri: Uri, mimeType: String, bytes: Long, startedAt: Long?, cutAt: Long,
            completeCall: Boolean = false, ranOnSeconds: Int = 0, appCall: Boolean = false,
            crashed: Boolean = false, savedMillis: Long = 0L,
            catalogued: Boolean = false,
            kind: SavedCallSteps.Kind = SavedCallSteps.Kind.CUT_OFF,
        ) {
            // The rescue published [uri] itself: RESCUED, with that URI as the proof (G16 §4.2). A repair publish catalogues itself (REPAIRED).
            if (!catalogued) RecordingCatalog.recordLocal(context, fileName, uri, bytes, startedAt ?: cutAt, com.baba.callvault.data.recordings.db.RecordingOrigin.RESCUED)
            val saved = SavedCallSteps.Saved(
                fileName, uri, mimeType, bytes, startedAt, kind, held = false,
                cut = SavedCallSteps.CutFacts(cutAt, completeCall, ranOnSeconds, appCall, crashed, savedMillis),
            )
            com.baba.callvault.utils.runCatchingSuspend { SavedCallSteps.afterSaved(saved, stepsFor(context)) }
                .onFailure { AppLogger.w(TAG, SafeLine.of(RescueLines.CUTOFF_AFTER_SAVE_FAILED, Arg.failure(it)).render()) }
        }

        /**
         * Whether the staging folder holds anything the rescue could act on: a staged recording, a leftover note, or
         * (R34) a merge temp old enough to remove, in staging or in [mergeTempDir].
         */
        internal fun hasStagedWork(stagingDir: File?, mergeTempDir: File? = null, nowMs: Long = System.currentTimeMillis()): Boolean =
            stagingDir?.listFiles().orEmpty().any { SafHelper.isStagedRecording(it) || it.name.endsWith(StagingNote.SUFFIX) } ||
                StaleTempSweep.hasStale(stagingDir, mergeTempDir, nowMs)

        /** What the sweep leaves behind a killed merge, and the always-on line saying what it did (R34). Never throws. */
        internal fun sweepStaleTemps(context: Context) {
            runCatching {
                val r = StaleTempSweep.run(SafHelper.stagingDirOrNull(context), mergeTempDir(context), System.currentTimeMillis())
                if (r.anythingToSay) {
                    RescueLog.record(
                        context,
                        SafeLine.of(
                            RescueLines.TEMP_SWEEP_REMOVED, Arg.count(r.mergeStageDeleted), Arg.count(r.mergeTempDeleted), Arg.bytes(r.bytesFreed),
                            Arg.count(r.noteLessStagedCount), Arg.bytes(r.noteLessStagedBytes),
                        ),
                    )
                }
            }.onFailure {
                RescueLog.record(context, SafeLine.of(RescueLines.TEMP_SWEEP_FAILED, Arg.failure(it)))
                AppLogger.w(TAG, SafeLine.of(RescueLines.TEMP_SWEEP_FAILED, Arg.failure(it)).render())
            }
        }

        /**
         * G16 §2.4 T13: the staging documents a killed publish left in the user's folder, from the staging register (never a
         * listing), within [StagingLeftoverSweep.BUDGET_MS] and [StagingLeftoverSweep.MAX_ROWS]. Not while a call is up, and it
         * stops before a delete or rename once one starts. Never throws; one line when it judged rows.
         */
        internal suspend fun sweepStagingLeftovers(context: Context) {
            com.baba.callvault.utils.runCatchingSuspend {
                val register = StagingRegister.of(context)
                val rows = register.rowsOrNull() ?: run {
                    RescueLog.record(context, SafeLine.of(RescueLines.TEMP_SWEEP_REGISTER_UNREADABLE))
                    return@runCatchingSuspend
                }
                if (rows.isEmpty()) return@runCatchingSuspend
                if (com.baba.callvault.system.storage.repair.CutOffRepairWorker.callUp(context)) return@runCatchingSuspend
                val report = StagingLeftoverSweep(LeftoverEnv(context, register))
                    .run(rows, System.currentTimeMillis(), stagingMinAgeMs(), StagedPublish.LIVE.toSet())
                if (report.deleted + report.finished + report.kept + report.dropped > 0) RescueLog.record(context, report.line)
            }.onFailure {
                RescueLog.record(context, SafeLine.of(RescueLines.TEMP_SWEEP_REGISTER_FAILED, Arg.cls(it)))
            }
        }

        /** 24 h, or the debug hook `g16_staging_age_ms` (device run 4). */
        private fun stagingMinAgeMs(): Long {
            val faults = com.baba.callvault.server.DebugFaults.current()
            return if (faults.has(com.baba.callvault.server.DebugFaults.Fault.G16_STAGING_AGE_MS)) {
                faults.ms(com.baba.callvault.server.DebugFaults.Fault.G16_STAGING_AGE_MS)
            } else {
                StagingLeftoverSweep.MIN_AGE_MS
            }
        }

        /** The phone side of [StagingLeftoverSweep]: a bounded tree adapter per row (its own slots), the catalog, the after-save step. */
        private class LeftoverEnv(private val context: Context, private val register: StagingRegister) : StagingLeftoverSweep.Env {
            private val start = android.os.SystemClock.elapsedRealtime()
            private val trees = HashMap<String, SafPublish.TreeSaf>()
            private fun tree(row: StagingRegister.Row) = trees.getOrPut(row.publishId) {
                SafPublish.sweepSaf(context, row.folder, "sweep-" + row.publishId, row.caller, start + StagingLeftoverSweep.BUDGET_MS)
            }
            override fun query(row: StagingRegister.Row, uri: String) = tree(row).query(uri)
            override fun contentKey(row: StagingRegister.Row, uri: String, size: Long) = tree(row).contentKey(uri, size)
            override fun findByName(row: StagingRegister.Row, name: String) = tree(row).findByName(name)
            override fun delete(row: StagingRegister.Row, uri: String) = tree(row).delete(uri)
            override fun rename(row: StagingRegister.Row, uri: String, name: String) = tree(row).rename(uri, name)
            override fun writeRunning(row: StagingRegister.Row) = tree(row).writeRunning(row.publishId)
            override fun createRunning(row: StagingRegister.Row) = tree(row).createRunning(row.publishId)
            override fun handBackRepair(row: StagingRegister.Row) {
                record(SafeLine.of(RescueLines.TEMP_SWEEP_REPAIR_HANDED_BACK))
                com.baba.callvault.system.storage.repair.CutOffRepairWorker.kick(context)
            }
            override fun privateSize(path: String): Long? = try {
                java.nio.file.Files.size(File(path).toPath())
            } catch (e: java.nio.file.NoSuchFileException) {
                null // gone: no other copy; any other error throws, and the row is kept
            }
            override suspend fun catalogued(name: String): Boolean? = RecordingCatalog.contains(context, name)
            override suspend fun mergeHeld(finalName: String): Boolean =
                com.baba.callvault.data.merge.MergeGuard.verdict(context, finalName) != com.baba.callvault.data.merge.MergeGuard.Verdict.FREE
            override suspend fun finish(row: StagingRegister.Row, uri: String, name: String, size: Long) {
                // The origin from the register's caller; the URI in our own register is the proof we wrote it (G16 §4.2).
                RecordingCatalog.recordLocal(
                    context, name, Uri.parse(uri), size, row.createdAt,
                    when (row.caller) {
                        StagingRegister.Caller.CALL, StagingRegister.Caller.VOIP -> com.baba.callvault.data.recordings.db.RecordingOrigin.RECORDED
                        StagingRegister.Caller.WAITING -> com.baba.callvault.data.recordings.db.RecordingOrigin.WAITING
                        StagingRegister.Caller.RESCUE -> com.baba.callvault.data.recordings.db.RecordingOrigin.RESCUED
                        StagingRegister.Caller.REPAIR -> com.baba.callvault.data.recordings.db.RecordingOrigin.REPAIRED
                        StagingRegister.Caller.MERGE -> com.baba.callvault.data.recordings.db.RecordingOrigin.MERGED
                    },
                )
                if (row.caller == StagingRegister.Caller.MERGE) return // catalogued as merged, without its merge manifest
                val mime = runCatching { tree(row).query(uri)?.mime }.getOrNull()?.takeIf { it.startsWith("audio/") }
                    ?: if (name.endsWith(".m4a", ignoreCase = true)) "audio/mp4" else "audio/ogg"
                SavedCallSteps.afterSaved(
                    context, SavedCallSteps.Saved(name, Uri.parse(uri), mime, size, null, SavedCallSteps.Kind.FINISHED, held = false, cut = null),
                )
            }
            override fun removeRow(row: StagingRegister.Row) { register.remove(row.publishId, durable = true) }
            override fun stageRow(row: StagingRegister.Row, uri: String) {
                register.update(row.publishId, durable = true) { it.copy(state = StagingRegister.State.STAGED, uri = uri) }
            }
            override fun keepRow(row: StagingRegister.Row, nextJudgeAt: Long) {
                register.update(row.publishId, durable = true) { it.copy(nextJudgeAt = nextJudgeAt, kept = it.kept + 1) }
            }
            override fun callUp(): Boolean = com.baba.callvault.system.storage.repair.CutOffRepairWorker.callUp(context)
            override fun elapsedMs(): Long = android.os.SystemClock.elapsedRealtime()
            override fun record(line: SafeLine) = RescueLog.record(context, line)
        }

        private fun mergeTempDir(context: Context): File? = File(context.cacheDir, "merge-temp").takeIf { it.isDirectory }

        /**
         * App start (review R17): queue the rescue only when something is staged. Queuing it unconditionally made a
         * phone that kills cached apps within minutes restart CallVault every two minutes, for a job with nothing to
         * do. Call end and the orphan-recorder check still queue it themselves. If the folder cannot be read, queue
         * as before.
         */
        fun scheduleAtStartIfNeeded(context: Context) {
            val needed = runCatching {
                hasStagedWork(SafHelper.stagingDirOrNull(context), mergeTempDir(context)) || registerNeedsWorkAtStart(context)
            }.getOrDefault(true)
            if (needed) schedule(context) else AppLogger.d(TAG, SafeLine.of(RescueLines.CUTOFF_NOTHING_STAGED).render())
        }

        /** The register's part of the start check (round 2, M3): asked at most once per process. */
        private val registerAsked = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * Whether a staging-register row needs the rescue (round 2, M3): CREATING or STAGED, old enough, past its backoff, and not a
         * publish live in this process. At most once per process start, so a phone that restarts CallVault every few minutes
         * never re-queues for the same rows (R17). An unreadable register is not a reason to queue (the next call end runs it).
         */
        internal fun registerNeedsWorkAtStart(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
            // Round 3 (Kotlin L3): the register is main-process-only; `:drive` runs the same Application.onCreate and never opens it.
            if (!isMainProcess(context)) return false
            if (!registerAsked.compareAndSet(false, true)) return false
            val rows = StagingRegister.of(context).rowsOrNull() ?: return false
            val minAge = stagingMinAgeMs()
            return rows.any { StagingRegister.needsWork(it, nowMs, minAge, StagedPublish.LIVE) }
        }

        internal fun resetStartCheckForTest() = registerAsked.set(false)

        private fun isMainProcess(context: Context): Boolean =
            runCatching { android.app.Application.getProcessName() == context.packageName }.getOrDefault(false)

        internal fun standbyBucketName(bucket: Int): SafeLine = when (bucket) {
            5 -> SafeLine.of(RescueLines.STANDBY_EXEMPTED)
            10 -> SafeLine.of(RescueLines.STANDBY_ACTIVE)
            20 -> SafeLine.of(RescueLines.STANDBY_WORKING_SET)
            30 -> SafeLine.of(RescueLines.STANDBY_FREQUENT)
            40 -> SafeLine.of(RescueLines.STANDBY_RARE)
            45 -> SafeLine.of(RescueLines.STANDBY_RESTRICTED)
            50 -> SafeLine.of(RescueLines.STANDBY_NEVER)
            else -> SafeLine.of(RescueLines.STANDBY_UNKNOWN, Arg.count(bucket))
        }

        private fun logStandbyBucket(context: Context) {
            val bucket = runCatching {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@runCatching SafeLine.of(RescueLines.STANDBY_NA)
                standbyBucketName(context.getSystemService(UsageStatsManager::class.java).appStandbyBucket)
            }.getOrElse { SafeLine.of(RescueLines.STANDBY_UNREADABLE) }
            RescueLog.record(context, SafeLine.of(RescueLines.CUTOFF_JOB_STARTED, Arg.line(bucket)))
        }

        /**
         * After a cut-off recording is in the library: the health card (the call it belongs to was cut off, not "not
         * recorded") and the notice. Shared with the waiting publisher, which saves a cut-off the same way (F3).
         */
        fun recordSaved(
            context: Context, fileName: String, startedAt: Long?, cutAt: Long, completeCall: Boolean = false,
            ranOnSeconds: Int = 0, appCall: Boolean = false, crashed: Boolean = false, savedMillis: Long = 0L,
        ) {
            val call = matchCall(context, startedAt, cutAt, completeCall)
            AppLogger.i(
                TAG,
                (if (call != null) SafeLine.of(RescueLines.CUTOFF_BELONGS_TO_CALL, Arg.epochMs(call.startedAt)) else SafeLine.of(RescueLines.CUTOFF_BELONGS_TO_NO_CALL)).render(),
            )
            if (call == null) {
                RescueLog.record(
                    context,
                    SafeLine.of(
                        RescueLines.CUTOFF_NO_CALL_MATCH, Arg.recording(fileName),
                        Arg.line(SafeLine.of(if (appCall) RescueLines.CUTOFF_NO_CALL_APP_NOTE else RescueLines.CUTOFF_NOTHING)),
                        Arg.line(SafeLine.of(if (completeCall) RescueLines.CUTOFF_NO_CALL_FULL_NOTE else RescueLines.CUTOFF_NOTHING)),
                    ),
                )
                // The call log may lag the call's end: look again a few times (saved in full only; the cut-off path is as before).
                // Not for an old file (a rescue long after its call): log lag is minutes, a re-check could not match it.
                if (completeCall && !appCall && System.currentTimeMillis() - cutAt <= OBSERVE_MAX_AGE_MS) scheduleObserve(context, fileName, startedAt, cutAt, 1)
            }
            val callEndedAt = call?.let { it.startedAt + it.durationSeconds * 1_000L }
            runCatching {
                val store = SetupHealthStore(context)
                if (completeCall) store.recordSavedInFull(call?.startedAt, callEndedAt)
                else store.recordCutOff(
                    System.currentTimeMillis(), call?.startedAt, callEndedAt, call?.label,
                    callAt = call?.startedAt ?: startedAt ?: cutAt, crashed = crashed, savedMillis = savedMillis,
                )
            }.onFailure { AppLogger.w(TAG, SafeLine.of(RescueLines.CUTOFF_STATUS_CARD_FAILED, Arg.failure(it)).render()) }
            if (!completeCall) {
                SilentFailureNotifier.noteCutOffRecordingSaved(context, fileName, crashed, savedMillis)
                return
            }
            // The recorder kept going through the app's death and the phone call's end is inside the file: say so.
            SilentFailureNotifier.noteCallSavedAfterRestart(context, fileName, ranOnSeconds)
        }
        private const val WORK_NAME = "cut_off_rescue"
        private const val STATE_PREFS = "cut_off_rescue_state"
        private const val KEY_BUSY_SINCE = "busy_since"
        private const val KEY_BACKED_OFF = "backed_off"
        private const val KEY_CALL_REASON_LOGGED = "call_reason_logged"

        private fun state(context: Context) = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

        /** True the first time in a busy spell; false after. */
        private fun markCallDeferralLogged(context: Context): Boolean = runCatching {
            val s = state(context)
            if (s.getBoolean(KEY_CALL_REASON_LOGGED, false)) false else { s.edit().putBoolean(KEY_CALL_REASON_LOGGED, true).apply(); true }
        }.getOrDefault(false)

        private fun clearBusy(context: Context) {
            runCatching { state(context).edit().remove(KEY_BUSY_SINCE).remove(KEY_BACKED_OFF).remove(KEY_CALL_REASON_LOGGED).apply() }
        }

        /** The ordinary request's delay for this run, tracking how long files have waited for a call. Never throws. */
        internal fun busyDelay(context: Context, waitingForCall: Boolean): Long = runCatching {
            if (!waitingForCall) { clearBusy(context); return@runCatching DELAY_MS }
            val s = state(context)
            val now = System.currentTimeMillis()
            val since = s.getLong(KEY_BUSY_SINCE, 0L).takeIf { it > 0L } ?: now.also { s.edit().putLong(KEY_BUSY_SINCE, it).apply() }
            if (!CutOffRescuePolicy.shouldBackOff(since, now)) return@runCatching DELAY_MS
            if (!s.getBoolean(KEY_BACKED_OFF, false)) {
                s.edit().putBoolean(KEY_BACKED_OFF, true).apply()
                RescueLog.record(context, SafeLine.of(RescueLines.CUTOFF_BUSY_BACKOFF, Arg.count((CutOffRescuePolicy.BUSY_BACKOFF_DELAY_MS / 60_000).toInt())))
            }
            CutOffRescuePolicy.BUSY_BACKOFF_DELAY_MS
        }.getOrDefault(DELAY_MS)

        internal fun isBackedOff(context: Context): Boolean = state(context).getBoolean(KEY_BACKED_OFF, false)
        private const val WORK_NAME_OBSERVE = "cut_off_rescue_observe"
        private const val KEY_ATTEMPT = "attempt"
        private const val KEY_OBSERVE_NAME = "observe_name"
        private const val KEY_OBSERVE_STARTED = "observe_started"
        private const val KEY_OBSERVE_CUT = "observe_cut"
        private const val OBSERVE_MAX_ATTEMPTS = 3
        private const val OBSERVE_RETRY_MS = 2 * 60_000L
        private const val OBSERVE_MAX_AGE_MS = 30 * 60_000L
        private const val WORK_NAME_CONFIRMED = "cut_off_rescue_confirmed"
        private const val KEY_CONFIRMED_FILE = "confirmed_file"
        private val runLock = Mutex()

        /** Writes a staged file into its folder; a seam for tests. */
        internal val defaultPublishStaged: (Context, Uri, String, String, File) -> Uri? = { ctx, folder, name, mime, file ->
            // A worker: durable. Resumes the call end's own publish when its note holds a token (a kill after the rename).
            val tokenToNote = SafPublish.noteCallbacks(file, durable = true)
            SafHelper.publishStagedRecording(
                ctx, folder, name, mime, file, StagingRegister.Caller.RESCUE, durable = true,
                resume = SafPublish.tokenOf(file), onCreated = tokenToNote, onRenamed = tokenToNote,
                shouldStop = { com.baba.callvault.system.storage.repair.CutOffRepairWorker.callUp(ctx) },
                keyFailures = SafPublish.keyFailuresOf(file), onKeyUnknown = SafPublish.countKeyFailure(file, durable = true),
            )
        }
        internal var publishStaged: (Context, Uri, String, String, File) -> Uri? = defaultPublishStaged

        /** How far back the call log is read to find the cut-off call: longer than any plausible call. */
        private const val CALL_LOOKBACK_MS = 12 * 60 * 60_000L

        /** A little over [CutOffRescuePolicy.QUIET_MS], so a file abandoned just now is quiet by the time we look. */
        private const val DELAY_MS = CutOffRescuePolicy.QUIET_MS + 30_000L

        /**
         * Queues the short-guard rescue of a file the orphan check stopped and marked ([OrphanStop]). Its own unique
         * name, appended, so no later call end (which replaces the quiet-wait request) can push it back.
         *
         * Delayed [CutOffRescuePolicy.CONFIRMED_QUIET_MS] and therefore NOT expedited: WorkManager rejects an expedited
         * request with an initial delay, and the delay is the point (the recorder answers "not recording" before the
         * muxer trailer is written). The file is published only once it has been quiet that long.
         */
        fun scheduleConfirmed(context: Context, file: File?, attempt: Int = 0) {
            runCatching {
                val builder = OneTimeWorkRequestBuilder<CutOffRescueWorker>()
                    .setInitialDelay(CutOffRescuePolicy.CONFIRMED_QUIET_MS, TimeUnit.MILLISECONDS)
                val data = Data.Builder().putInt(KEY_ATTEMPT, attempt)
                if (file != null) data.putString(KEY_CONFIRMED_FILE, file.absolutePath)
                builder.setInputData(data.build())
                WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_CONFIRMED, ExistingWorkPolicy.APPEND_OR_REPLACE, builder.build())
            }.onFailure {
                // Enqueue failures are mostly asynchronous (they never reach here); the stop path has already queued the
                // quiet-wait run, so this synchronous fallback is only a second line of defence. Kept simple on purpose.
                RescueLog.record(context, SafeLine.of(RescueLines.CUTOFF_INSTANT_NOT_QUEUED, Arg.failure(it)))
                AppLogger.w(TAG, SafeLine.of(RescueLines.CUTOFF_INSTANT_SCHEDULE_FAILED, Arg.failure(it)).render())
                requeueQuiet(context, DELAY_MS)
            }
        }

        private fun scheduleObserve(context: Context, name: String, startedAt: Long?, cutAt: Long, attempt: Int) {
            runCatching {
                val data = Data.Builder().putString(KEY_OBSERVE_NAME, name).putLong(KEY_OBSERVE_STARTED, startedAt ?: -1L)
                    .putLong(KEY_OBSERVE_CUT, cutAt).putInt(KEY_ATTEMPT, attempt).build()
                val request = OneTimeWorkRequestBuilder<CutOffRescueWorker>()
                    .setInitialDelay(OBSERVE_RETRY_MS, TimeUnit.MILLISECONDS).setInputData(data).build()
                WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_OBSERVE, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            }.onFailure { RescueLog.record(context, SafeLine.of(RescueLines.CUTOFF_OBSERVE_NOT_QUEUED, Arg.recording(name), Arg.failure(it))) }
        }

        /** A saved-in-full file is matched on "started with the recording, ended before the cut"; a cut-off on "up at the cut". */
        private fun matchCall(context: Context, startedAt: Long?, cutAt: Long, completeCall: Boolean): CallLogEntry? {
            val entries = CallLogReader.entriesSince(context, cutAt - CALL_LOOKBACK_MS)
            return if (completeCall) CutOffRescuePolicy.matchCompleteCall(entries, startedAt, cutAt)
            else CutOffRescuePolicy.matchCall(entries, startedAt, cutAt)
        }

        /** The orphan-check trigger a run uses: the short safety net's own name, else the ordinary rescue's. */
        internal fun settleTrigger(callEndCheck: Boolean): com.baba.callvault.services.recording.SettleTrigger =
            if (callEndCheck) com.baba.callvault.services.recording.SettleTrigger.CALL_END_CHECK else com.baba.callvault.services.recording.SettleTrigger.RESCUE_CHECK

        /** How long after a phone call ends the safety net runs, should the in-process 3 s check never have run (frozen app). */
        internal const val CALL_END_CHECK_DELAY_MS = 20_000L
        private const val WORK_NAME_CALL_END = "cut_off_rescue_call_end"
        private const val KEY_CALL_END_CHECK = "call_end_check"

        /**
         * A phone call ended with a recording nobody here owns: a second orphan check ~20 s later, from WorkManager, which
         * runs even when the app process was frozen at +3 s (OnePlus 9, 2026-11-22). The 2-minute rescue stays as is.
         */
        fun scheduleCallEndCheck(context: Context) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<CutOffRescueWorker>()
                    .setInitialDelay(CALL_END_CHECK_DELAY_MS, TimeUnit.MILLISECONDS)
                    .setInputData(Data.Builder().putBoolean(KEY_CALL_END_CHECK, true).build())
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_CALL_END, ExistingWorkPolicy.REPLACE, request)
            }.onFailure { RescueLog.record(context, SafeLine.of(RescueLines.CUTOFF_CALL_END_NOT_QUEUED, Arg.failure(it))) }
        }

        /** Looks for cut-off recordings shortly. Safe to call often: the latest request replaces earlier ones. */
        fun schedule(context: Context) {
            clearBusy(context) // a call end, an app start or an orphan stop: back to the normal pace
            requeueQuiet(context, DELAY_MS)
        }

        /** The worker's own re-queue: like [schedule] but keeps the busy tracking (and its back-off). */
        private fun requeueQuiet(context: Context, delayMs: Long) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<CutOffRescueWorker>()
                    .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            }.onFailure { AppLogger.w(TAG, SafeLine.of(RescueLines.CUTOFF_CHECK_SCHEDULE_FAILED, Arg.failure(it)).render()) }
        }
    }
}
