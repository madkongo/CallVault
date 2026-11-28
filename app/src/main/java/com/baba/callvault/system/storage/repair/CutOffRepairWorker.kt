/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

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
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.system.storage.SavedCallSteps
import com.baba.callvault.system.storage.CutOffRescueWorker
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.system.storage.PhoneCallState
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.WaitingPublisher
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.system.storage.WaitingRecordingsWorker
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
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
        val originals = OriginalRepairRunner(OriginalRepairEnv(applicationContext) { isStopped })
        try {
            when (runBoth(runner::runOnce, originals::runOnce, FileTurns(File(File(applicationContext.filesDir, ClockChangeLog.DIR), FAIR_TURN_FILE)))) {
                CutOffRepairRunner.Run.RETRY_CALL, CutOffRepairRunner.Run.RETRY_LATER -> Result.retry()
                CutOffRepairRunner.Run.MORE -> { kick(applicationContext); Result.success() }
                CutOffRepairRunner.Run.DONE -> Result.success()
            }
        } catch (e: CancellationException) {
            // A WorkManager stop or cancellation, not our own call check: one attempt for the raw or original this run held (E6).
            runner.current?.let { com.baba.callvault.utils.runCatchingSuspend { runner.onStopped(it) } }
            originals.current?.let { com.baba.callvault.utils.runCatchingSuspend { originals.onStopped(it) } }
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
        @LegacyAlwaysOnLine
        override fun record(line: String) = CallEndLog.record(context, line)
        override fun kickPublisher() = WaitingRecordingsWorker.schedule(context)

        override suspend fun repair(raw: File, out: File, shouldStop: () -> Boolean): RepairOutcome {
            val dir = repairDir()
            if (com.baba.callvault.BuildConfig.DEBUG && RepairDebugFaults.take(dir, RepairDebugFaults.Fault.REPAIR_FORCE_FAIL)) {
                return RepairOutcome(RepairOutcome.Result.FAILED, RepairOutcome.Reason.VERIFY, format = "fault")
            }
            val slow = com.baba.callvault.BuildConfig.DEBUG && RepairDebugFaults.take(dir, RepairDebugFaults.Fault.REPAIR_SLOW)
            val stop: () -> Boolean = if (!slow) shouldStop else { { Thread.sleep(1_000L); shouldStop() } }
            return repairWith(raw, out, stop)
        }

        private suspend fun repairWith(raw: File, out: File, shouldStop: () -> Boolean): RepairOutcome {
            val note = StagingNote.fileFor(raw).takeIf { it.exists() }?.let { com.baba.callvault.utils.runCatchingSuspend { StagingNote.decode(it.readText()) }.getOrNull() }
            val clockLines = ClockChangeLog.read(repairDir())
            val inputs = { journalBoot: Int?, journalStamp: Long? ->
                RateFromReading.Inputs(
                    noteStartedElapsedMs = note?.startedElapsedMs, noteBootCount = note?.bootCount, noteStartedWallMs = note?.startedAtMillis,
                    journalBootCount = journalBoot, journalLastStampMs = journalStamp, rawLastModifiedMs = raw.lastModified(),
                    wallNowMs = System.currentTimeMillis(), elapsedNowMs = CaptureClock.elapsedMs(), bootNow = CaptureClock.cachedBootCount(),
                    clockChangedDuringCall = ClockChangeLog.changedDuring(clockLines, note?.bootCount, note?.startedElapsedMs, note?.startedAtMillis, raw.lastModified()),
                )
            }
            return CutOffRepair(media).repair(CutOffRepair.Input(raw, AacJournal.fileFor(raw), out, inputs, reference = ReferenceConfig.forRun(context)::forChannels, shouldStop = shouldStop))
        }

        override fun publish(raw: File, out: File, name: String, mime: String, repairId: String, budgetMs: Long, shouldStop: () -> Boolean): RepairPublish.Result =
            RepairFolder.publish(context, folder, raw, out, name, mime, repairId, budgetMs, shouldStop)

        @LegacyAlwaysOnLine
        override suspend fun afterPublished(raw: File, uri: String, name: String, mime: String) {
            if (com.baba.callvault.BuildConfig.DEBUG && RepairDebugFaults.take(repairDir(), RepairDebugFaults.Fault.REPAIR_CRASH_AFTER_PUBLISH)) android.os.Process.killProcess(android.os.Process.myPid())
            val note = StagingNote.fileFor(raw).takeIf { it.exists() }?.let { com.baba.callvault.utils.runCatchingSuspend { StagingNote.decode(it.readText()) }.getOrNull() }
            val bytes = DocumentFile.fromSingleUri(context, uri.toUri())?.length() ?: 0L
            // G02-E §5c step 3 writes its own library entry (G16 L1): REPAIRED, with its publish URI as the proof (G16 §4.2), so the
            // after-save step is told it is catalogued: no second upsert.
            RecordingCatalog.recordLocal(context, name, uri.toUri(), bytes, note?.startedAtMillis ?: raw.lastModified(), com.baba.callvault.data.recordings.db.RecordingOrigin.REPAIRED)
            CutOffRescueWorker.afterPublished(
                context, name, uri.toUri(), mime, bytes, note?.startedAtMillis, raw.lastModified(),
                ranOnSeconds = note?.ranOnSeconds ?: 0, appCall = note?.appCall ?: false,
                catalogued = true, kind = SavedCallSteps.Kind.REPAIRED,
            )
        }

        override fun notice(kind: CutOffRepairRunner.Notice) = postNotice(context, kind)
    }

    companion object {
        /** How many runs in a row the waiting queue took before the originals get a turn (Kotlin review LOW 1). */
        const val FAIR_TURN_AFTER = 3
        private const val FAIR_TURN_FILE = "fair_turns"


        /**
         * One repair per run, across both queues (design §4a). A pending waiting raw (a fresh cut-off call) goes first, then the oldest
         * pending 2.5.1 original. After [FAIR_TURN_AFTER] runs in a row that the waiting queue took without emptying (a raw stuck on no
         * space or an unsettled publish, or a long stream of fresh calls), the next run serves the originals first, so a stuck raw never
         * starves them (Kotlin review LOW 1). A call up stops both and counts nothing.
         */
        internal suspend fun runBoth(
            waiting: suspend () -> CutOffRepairRunner.Run, originals: suspend () -> CutOffRepairRunner.Run, turns: RepairTurns = NoTurns,
        ): CutOffRepairRunner.Run {
            if (turns.get() >= FAIR_TURN_AFTER) {
                turns.set(0)
                val o = originals()
                if (o != CutOffRepairRunner.Run.DONE) return o
            }
            val first = waiting()
            return when (first) {
                CutOffRepairRunner.Run.DONE -> { turns.set(0); originals() }
                CutOffRepairRunner.Run.RETRY_CALL -> first
                else -> { turns.set(turns.get() + 1); first }
            }
        }

        /** The repair's notice (§5e). Never throws. */
        fun postNotice(context: Context, kind: CutOffRepairRunner.Notice) {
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

/** The count of runs the waiting queue took in a row, for the originals' fair turn; durable across processes. Unreadable is 0. */
internal interface RepairTurns { fun get(): Int; fun set(value: Int) }

private object NoTurns : RepairTurns { override fun get() = 0; override fun set(value: Int) = Unit }

/** App-private, the repair worker's only: an unreadable or missing file reads 0, which only delays the originals' turn. */
private class FileTurns(private val file: java.io.File) : RepairTurns {
    override fun get(): Int = runCatching { file.readText().trim().toInt() }.getOrDefault(0)
    override fun set(value: Int) { runCatching { file.parentFile?.mkdirs(); file.writeText(value.toString()) } }
}
