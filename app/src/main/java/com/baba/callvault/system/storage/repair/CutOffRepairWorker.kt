/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.provider.DocumentsContract
import android.telephony.TelephonyManager
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.media.journal.AacJournal
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.CutOffRescueWorker
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.system.storage.PhoneCallState
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.WaitingPublisher
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.system.storage.WaitingRecordingsWorker
import com.baba.callvault.utils.AppLogger
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The one runner of cut-off repairs (G02-E §4a): unique work `cut_off_repair`, APPEND_OR_REPLACE, so runs are serial. Its requests
 * carry no input and it returns no output: the queue is the waiting notes on disk ([RepairState]). The rescue, the waiting
 * publisher and the card only write that state and call [kick]; nothing repairs inline.
 */
class CutOffRepairWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val runner = CutOffRepairRunner(PhoneEnv(applicationContext) { isStopped })
        try {
            when (runner.runOnce()) {
                CutOffRepairRunner.Run.RETRY_CALL -> Result.retry()
                CutOffRepairRunner.Run.MORE -> { kick(applicationContext); Result.success() }
                CutOffRepairRunner.Run.DONE -> Result.success()
            }
        } catch (e: CancellationException) {
            // A WorkManager stop or cancellation, not our own call check: one attempt for the raw this run held (E6).
            runner.current?.let { com.baba.callvault.utils.runCatchingSuspend { runner.onStopped(it) } }
            throw e
        }
    }

    private class PhoneEnv(private val context: Context, private val isStopped: () -> Boolean) : CutOffRepairRunner.Env {
        private val media = AndroidRepairMedia()
        private val folder: Uri? = AppPreferences(context).getRecordingFolderUri()

        override fun callActive(): Boolean = callUp(context)
        override fun adoptUnfinished() = UnfinishedRecordings.adoptAll(context)
        override fun waitingFiles(): List<File> = WaitingRecordings.files(context)
        override fun isLive(file: File): Boolean = LiveStagingFiles.isLive(file)
        override fun freeBytes(): Long = runCatching { context.filesDir.usableSpace }.getOrDefault(-1L)
        override fun elapsedMs(): Long = CaptureClock.elapsedMs()
        override fun repairDir(): File = File(context.filesDir, ClockChangeLog.DIR).apply { mkdirs() }
        override fun stopped(): Boolean = isStopped()
        override fun newId(): String = UUID.randomUUID().toString()
        override fun record(line: String) = CallEndLog.record(context, line)
        override fun kickPublisher() = WaitingRecordingsWorker.schedule(context)

        override fun repair(raw: File, out: File, shouldStop: () -> Boolean): RepairOutcome {
            val note = StagingNote.fileFor(raw).takeIf { it.exists() }?.let { runCatching { StagingNote.decode(it.readText()) }.getOrNull() }
            val clockLines = ClockChangeLog.read(repairDir())
            val inputs = { journalBoot: Int?, journalStamp: Long? ->
                RateFromReading.Inputs(
                    noteStartedElapsedMs = note?.startedElapsedMs, noteBootCount = note?.bootCount, noteStartedWallMs = note?.startedAtMillis,
                    journalBootCount = journalBoot, journalLastStampMs = journalStamp, rawLastModifiedMs = raw.lastModified(),
                    wallNowMs = System.currentTimeMillis(), elapsedNowMs = CaptureClock.elapsedMs(), bootNow = CaptureClock.cachedBootCount(),
                    clockChangedDuringCall = ClockChangeLog.changedDuring(clockLines, note?.bootCount, note?.startedElapsedMs, note?.startedAtMillis, raw.lastModified()),
                )
            }
            return CutOffRepair(media).repair(CutOffRepair.Input(raw, AacJournal.fileFor(raw), out, inputs, reference = null, shouldStop = shouldStop))
        }

        override fun publish(raw: File, out: File, name: String, mime: String, repairId: String): RepairPublish.Result {
            val target = folder ?: return RepairPublish.Result.Retry("no_folder")
            if (SafHelper.folderProblem(context, target) != null) return RepairPublish.Result.Retry("folder_not_usable")
            val dir = DocumentFile.fromTreeUri(context, target) ?: return RepairPublish.Result.Retry("folder_not_usable")
            val saf = object : RepairPublish.Saf {
                override fun create(name: String, mime: String): Pair<String, String>? = dir.createFile(mime, name)?.let { doc ->
                    doc.uri.toString() to (runCatching { doc.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: name)
                }
                override fun write(uri: String): Boolean = SafHelper.writeStagedFileToUri(context, out, uri.toUri())
                override fun size(uri: String): Long? {
                    val doc = DocumentFile.fromSingleUri(context, uri.toUri()) ?: return null
                    if (!doc.exists()) return null
                    return doc.length()
                }
                override fun find(name: String): RepairPublish.Found? =
                    dir.findFile(name)?.let { RepairPublish.Found(it.uri.toString(), it.length(), it.lastModified()) }
                override fun delete(uri: String): Boolean = DocumentsContract.deleteDocument(context.contentResolver, uri.toUri())
            }
            val notes = object : RepairPublish.Notes {
                override fun get(key: String): String? = RepairState.fields(raw)?.get(key)
                override fun commit(changes: Map<String, String?>): Boolean = RepairState.update(raw, changes)
            }
            return RepairPublish(saf, notes).publish(repairId, name, mime, out.length(), System.currentTimeMillis(), WaitingPublisher::candidates)
        }

        override suspend fun afterPublished(raw: File, uri: String, name: String, mime: String) {
            val note = StagingNote.fileFor(raw).takeIf { it.exists() }?.let { com.baba.callvault.utils.runCatchingSuspend { StagingNote.decode(it.readText()) }.getOrNull() }
            val bytes = DocumentFile.fromSingleUri(context, uri.toUri())?.length() ?: 0L
            CutOffRescueWorker.afterPublished(
                context, name, uri.toUri(), mime, bytes, note?.startedAtMillis, raw.lastModified(),
                ranOnSeconds = note?.ranOnSeconds ?: 0, appCall = note?.appCall ?: false,
            )
        }

        override fun notice(kind: CutOffRepairRunner.Notice) {
            val text = context.getString(
                when (kind) {
                    CutOffRepairRunner.Notice.REPAIRED -> R.string.recording_repaired
                    CutOffRepairRunner.Notice.FAILED -> R.string.recording_error_repair_failed
                    CutOffRepairRunner.Notice.UNVERIFIED -> R.string.recording_repaired_unverified
                    CutOffRepairRunner.Notice.PARTIAL -> R.string.recording_repaired_partial
                },
            )
            runCatching { com.baba.callvault.services.recording.RecordingNotificationHelper(context).showErrorNotification(text) }
                .onFailure { AppLogger.w(TAG, "Could not post the repair notice: ${it.message}") }
        }
    }

    companion object {
        private const val TAG = "CV:CutOffRepair"
        const val WORK_NAME = "cut_off_repair"

        /**
         * Whether a call is up, for the repair: an unreadable state counts as a call (§4a: G04's rule, until G04 merges), so a repair
         * never starts, and a running one stops, when the state cannot be read.
         */
        fun callUp(context: Context): Boolean {
            val mode = runCatching { context.getSystemService(AudioManager::class.java)?.mode }.getOrNull()
            @Suppress("DEPRECATION")
            val carrier = runCatching { context.getSystemService(TelephonyManager::class.java)?.callState }.getOrNull()
            if (mode == null || carrier == null) return true
            return PhoneCallState.decide(mode, carrier)
        }

        /** At app start: kicks a run when `unfinished_recordings` holds a raw or a waiting raw is pending. Blocking reads: background only. */
        fun kickIfPending(context: Context) {
            val unfinished = UnfinishedRecordings.raws(File(context.filesDir, UnfinishedRecordings.DIR).takeIf { it.isDirectory })
            val pending = runCatching { WaitingRecordings.files(context).any { RepairState.state(it) == RepairState.PENDING } }.getOrDefault(true)
            if (unfinished.isNotEmpty() || pending) kick(context)
        }

        /** Queues one run: no input data, ever (r2 N5). Never throws. */
        fun kick(context: Context) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<CutOffRepairWorker>()
                    .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            }.onFailure { AppLogger.e(TAG, "Could not queue the repair worker: ${it.message}", it) }
        }

        /**
         * The single entry point for the rescue, the waiting publisher and the card (§5b): marks [raw] pending in its note when it has
         * no repair state yet, then kicks the worker. Returns the state the raw now has.
         */
        fun enqueue(context: Context, raw: File): String? {
            val state = RepairState.state(raw)
            if (state == null && RepairState.update(raw, mapOf(RepairState.KEY to RepairState.PENDING))) {
                CallEndLog.record(context, "repair: ${CallEndLog.safeName(raw.name)} does not play (not finished); queued for repair, not saved to the folder yet")
                kick(context)
                return RepairState.PENDING
            }
            if (state == RepairState.PENDING) kick(context)
            return state
        }
    }
}
