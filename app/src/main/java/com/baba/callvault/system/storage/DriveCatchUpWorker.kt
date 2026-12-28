/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.isAfterCallBackupWhileWaiting
import com.baba.callvault.utils.PromotedWork
import android.content.Context
import androidx.core.net.toUri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.DriveCatchUpEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.DriveLines
import java.util.concurrent.TimeUnit

/**
 * The Immediate-mode catch-up (G16 §4.4, the prevention net for CH13, M5): once a day, every own (or UNKNOWN) recording that has a
 * device copy and no Drive copy is handed to the after-call copy again, rebuilt from the CATALOG (never from WorkManager input, M6),
 * with its sidecars when their setting is on. A Drive copy the user deleted (`driveGoneAt`) is not re-uploaded; a name that keeps
 * failing backs off 1, 3, 7, then 30 days (`drive_catchup`), and its give-up notice is posted once per episode.
 *
 * Runs only when the target is not LOCAL and the schedule is IMMEDIATE (the Daily/Weekly sweep covers the rest). Q35: no network is
 * not a failure (the constraint waits for one); an unreadable catalog retries with back-off; nothing is given up silently.
 */
class DriveCatchUpWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    /** The one owner of this run's foreground start (BabApps #576): see [com.baba.callvault.utils.ForegroundPromotion]. */
    private val promotion = com.baba.callvault.utils.ForegroundPromotion(this)

    override suspend fun doWork(): Result = promotion.settling { runWork() }

    private suspend fun runWork(): Result {
        // G09-A F2: the Immediate-mode catch-up copies to Drive, so it waits while the distribution is frozen; the lift reschedules it.
        if (com.baba.callvault.data.settings.FreezeGate.holds(applicationContext, com.baba.callvault.data.settings.FrozenConsumer.DRIVE_COPY)) return Result.success()
        val minAge = inputData.getLong(KEY_MIN_AGE_MS, DriveCatchUp.DEFAULT_MIN_AGE_MS)
        val ignoreBackoff = inputData.getBoolean(KEY_IGNORE_BACKOFF, false)
        val report = DriveCatchUp.run(
            applicationContext, System.currentTimeMillis(), minAge, ignoreBackoff,
            isStopped = { isStopped },
            onFirstProof = { promotion.promote(com.baba.callvault.transcription.HeavyWorkNotification.forDriveCheck(applicationContext, com.baba.callvault.transcription.HeavyWorkNotification.DRIVE_CATCH_UP_NOTIFICATION_ID)) },
        ) ?: return Result.retry()
        AppLogger.i(TAG, "Catch-up: requeued=${report.requeued} backoff=${report.backoff} gone_by_user=${report.goneByUser}")
        return Result.success()
    }

    companion object {
        private const val TAG = "CV:DriveCatchUp"
        const val WORK_NAME = "cv_drive_catchup"
        const val NOW_WORK_NAME = "cv_drive_catchup_now"

        /** The unique name of a [runNow] request with these flags. */
        internal fun nowWorkName(minAgeMs: Long, ignoreBackoff: Boolean) = "$NOW_WORK_NAME:$minAgeMs:$ignoreBackoff"
        const val KEY_MIN_AGE_MS = "minAgeMs"
        const val KEY_IGNORE_BACKOFF = "ignoreBackoff"
        private const val PERIOD_HOURS = 24L

        /** The network a catch-up (and the copies it queues) waits for: T6 (G16 §4.1). */
        fun constraints(context: Context): Constraints = DriveNetworkRule.copyConstraints(context)

        /**
         * Schedules the daily catch-up when the target is not LOCAL and the schedule is IMMEDIATE, else cancels it. Called by
         * [SyncScheduler.apply] (app start, Settings, the end of a call), so it follows every change of target or mode. The request is
         * REPLACEd only when its network rule changed (the signature), so a plain re-application keeps its place.
         */
        fun apply(context: Context) {
            val prefs = AppPreferences(context)
            val wm = WorkManager.getInstance(context)
            val state = context.applicationContext.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
            if (prefs.getStorageTarget() == StorageTarget.LOCAL || prefs.getSyncScheduleMode() != SyncScheduleMode.IMMEDIATE) {
                PromotedWork.cancelUniqueWork(wm, WORK_NAME)
                state.edit().remove(KEY_SIGNATURE).apply()
                return
            }
            val signature = DriveNetworkRule.signature(context)
            val policy = if (state.getString(KEY_SIGNATURE, null) == signature) ExistingPeriodicWorkPolicy.KEEP else ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE
            val request = PeriodicWorkRequestBuilder<DriveCatchUpWorker>(PERIOD_HOURS, TimeUnit.HOURS)
                .setConstraints(constraints(context))
                .setInitialDelay(PERIOD_HOURS, TimeUnit.HOURS)
                .build()
            PromotedWork.enqueueUniquePeriodic(wm, WORK_NAME, policy, request)
            state.edit().putString(KEY_SIGNATURE, signature).apply()
        }

        /**
         * One catch-up now ([minAgeMs] 0: even a call that just ended; [ignoreBackoff]: names in back-off too). Each set of flags has its
         * own unique name (round 2, M3), so a later request with weaker flags ("Upload again" after the Wi-Fi requeue) never replaces a
         * pending one with stronger flags; REPLACE only swaps a request for an identical one with the current network rule.
         */
        fun runNow(context: Context, minAgeMs: Long = 0L, ignoreBackoff: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<DriveCatchUpWorker>()
                .setInputData(Data.Builder().putLong(KEY_MIN_AGE_MS, minAgeMs).putBoolean(KEY_IGNORE_BACKOFF, ignoreBackoff).build())
                .setConstraints(constraints(context))
                .build()
            PromotedWork.enqueueUnique(WorkManager.getInstance(context), nowWorkName(minAgeMs, ignoreBackoff), ExistingWorkPolicy.REPLACE, request)
        }

        private const val STATE_FILE = "cv_drive_catchup"
        private const val KEY_SIGNATURE = "signature"
    }
}

/** The catch-up's selection and its one run, apart from WorkManager so a test drives it with a fake clock. */
object DriveCatchUp {
    /** A call is given an hour to reach Drive by its own after-call copy before the catch-up queues it again. */
    const val DEFAULT_MIN_AGE_MS = 60 * 60_000L
    private const val DAY_MS = 24 * 60 * 60_000L

    /** The wait after the n-th catch-up attempt of one name: 1, 3, 7, then 30 days (M5b). */
    private val BACKOFF_DAYS = longArrayOf(1, 3, 7, 30)

    fun nextAt(attempts: Int, now: Long): Long = now + BACKOFF_DAYS[(attempts - 1).coerceIn(0, BACKOFF_DAYS.size - 1)] * DAY_MS

    data class Report(val requeued: Int, val backoff: Int, val goneByUser: Int) {
        val any: Boolean get() = requeued > 0 || backoff > 0 || goneByUser > 0
        fun line(): SafeLine = SafeLine.of(DriveLines.CATCHUP_REPORT, Arg.count(requeued), Arg.count(backoff), Arg.count(goneByUser))
    }

    data class Selection(val queue: List<RecordingEntry>, val backoff: Int, val goneByUser: Int)

    /**
     * The copies to queue (§4.4 query): a device copy and no Drive copy; older than [minAgeMs]; own or UNKNOWN (T5); may go to the
     * cloud and not held for a keep-or-delete answer or superseded; not marked deleted in Drive (counted); not in back-off unless
     * [ignoreBackoff] (counted). A sidecar row is never one (its recording carries it).
     */
    fun select(
        rows: List<RecordingEntry>, ownership: FileOwnership, held: Set<String>, superseded: Set<String>,
        backoff: Map<String, DriveCatchUpEntry>, now: Long, minAgeMs: Long, ignoreBackoff: Boolean,
        /** BabApps #582: names a merge or un-merge holds (a pre-filter only: the copy worker's lease decides). */
        mergeHeld: (String) -> Boolean = { false },
    ): Selection {
        var waiting = 0
        var gone = 0
        val queue = ArrayList<RecordingEntry>()
        for (r in rows) {
            if (r.localUri == null || r.driveUri != null) continue
            if (RecordingCatalog.isSidecarFile(r.displayName)) continue
            // A call a merge or un-merge holds is not queued now; the next catch-up sees it again.
            if (mergeHeld(r.displayName)) continue
            // A header-only stub holds no audio (N10, the sweep's rule): never uploaded, never moved (round 2, L1).
            if (CloudCopyPolicy.noAudioStubReason(r.displayName, r.localSizeBytes ?: 0L) != null) continue
            if (r.lastModified > 0L && now - r.lastModified < minAgeMs) continue
            val owner = ownership.classOf(r.displayName)
            if (owner == Ownership.FOREIGN) continue
            if (!CloudCopyPolicy.mayGoToCloud(r.displayName) || AfterCallPolicy.isHeldFile(r.displayName, held) || r.displayName in superseded) continue
            if (r.driveGoneAt != null) { gone++; continue }
            if (!ignoreBackoff && (backoff[r.displayName]?.nextAt ?: 0L) > now) { waiting++; continue }
            queue += r
        }
        return Selection(queue, waiting, gone)
    }

    /** Tests only: stands in for the `:drive` copier of the move step. Null (the real [DriveCopyClient]) in the app. */
    @androidx.annotation.VisibleForTesting
    @Volatile internal var copierFactory: ((Context) -> DriveCopier)? = null

    /** Tests only: the device side of the move proofs. */
    @androidx.annotation.VisibleForTesting
    @Volatile internal var deviceForTest: MoveProof.DeviceSide? = null

    /** Tests only: the network and call reads of the move step. */
    @androidx.annotation.VisibleForTesting
    @Volatile internal var networkForTest: (() -> com.baba.callvault.data.recordings.DrivePresencePass.Network)? = null

    /**
     * One catch-up. Null when the catalog (or a list it needs) cannot be read: the worker retries with back-off. In Drive-only mode it
     * then finishes moves ([moveStep]); [isStopped] is the worker's own stop (never DriveCopyStop), [onFirstProof] its foreground.
     */
    suspend fun run(
        context: Context, now: Long, minAgeMs: Long, ignoreBackoff: Boolean,
        isStopped: () -> Boolean = { false }, onFirstProof: suspend () -> Unit = {},
    ): Report? {
        val prefs = AppPreferences(context)
        if (prefs.getStorageTarget() == StorageTarget.LOCAL || prefs.getSyncScheduleMode() != SyncScheduleMode.IMMEDIATE) return Report(0, 0, 0)
        val db = RecordingDatabase.get(context)
        val dao = db.driveCatchUpDao()
        com.baba.callvault.utils.runCatchingSuspend { dao.pruneFinished() }
        val rows = RecordingCatalog.allOrNull(context) ?: return null.also { UsbDebuggingEvents.record(context, SafeLine.of(DriveLines.CATCHUP_CATALOG_UNREADABLE)) }
        val ownership = FileOwnership.load(context) ?: return null
        val superseded = com.baba.callvault.data.recordings.SupersededOriginals.namesOrNull(context) ?: return null
        val backoff = com.baba.callvault.utils.runCatchingSuspend { dao.all().associateBy { it.displayName } }.getOrNull() ?: return null
        // Unreadable store: UNKNOWN, never "nothing held" (BabApps #548, M1). The run stops; the next one tries again.
        val backupOn = prefs.isAfterCallBackupWhileWaiting()
        val noUpload = AfterCallDecisions.noUploadNamesOrNull(context, backupOn)
        val deviceKept = AfterCallDecisions.deviceKeptNamesOrNull(context)
        if (noUpload == null || deviceKept == null) {
            UsbDebuggingEvents.record(context, SafeLine.of(DriveLines.SWEEP_NOT_STARTED_HELD_UNREADABLE))
            return null
        }
        val pick = select(rows, ownership, noUpload, superseded, backoff, now, minAgeMs, ignoreBackoff, com.baba.callvault.data.merge.MergeGuard.heldPredicate(context))
        val sidecars = sidecarUris(context, prefs)
        var requeued = 0
        for (r in pick.queue) {
            if (isStopped()) break // the worker was stopped: the rest is queued by the next run (Kotlin L4)
            val uri = r.localUri?.toUri() ?: continue
            if (!StorageRouter.routeCopy(context, uri, r.displayName, mimeOf(r.displayName), fromCatchUp = true)) continue
            routeSidecars(context, r.displayName, sidecars)
            val prev = backoff[r.displayName]
            val attempts = (prev?.attempts ?: 0) + 1
            com.baba.callvault.utils.runCatchingSuspend {
                dao.upsert(DriveCatchUpEntry(r.displayName, attempts, nextAt(attempts, now), prev?.notifiedEpisode ?: 0L))
            }
            requeued++
        }
        val report = Report(requeued, pick.backoff, pick.goneByUser)
        val reportLine: SafeLine = report.line()
        if (report.any) UsbDebuggingEvents.record(context, reportLine)
        if (prefs.getStorageTarget() == StorageTarget.DRIVE) moveStep(context, now, rows, ownership, noUpload + deviceKept, isStopped, onFirstProof)
        return report
    }

    /**
     * Immediate + Drive-only (G16 §4.3, r3 N4): the move candidates are own rows with a device copy and a Drive reference, not skipped
     * (M2) and not held. None: the step stops here, with no listing and no copier start. Otherwise one MSG_LIST updates their sightings
     * (a loading or unanswered listing changes nothing), then T4 runs unchanged ([MoveProof]).
     */
    private suspend fun moveStep(
        context: Context, now: Long, rows: List<RecordingEntry>, ownership: FileOwnership, held: Set<String>,
        isStopped: () -> Boolean, onFirstProof: suspend () -> Unit,
    ) {
        // One move step at a time in this process (round 3, R2-L2): two catch-ups (periodic and now) never prove or upload one name twice.
        if (!moveLock.tryLock()) {
            UsbDebuggingEvents.record(context, SafeLine.of(DriveLines.CATCHUP_MOVE_RUNNING))
            return
        }
        try {
            moveStepLocked(context, now, rows, ownership, held, isStopped, onFirstProof)
        } finally {
            moveLock.unlock()
        }
    }

    private val moveLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun moveStepLocked(
        context: Context, now: Long, rows: List<RecordingEntry>, ownership: FileOwnership, held: Set<String>,
        isStopped: () -> Boolean, onFirstProof: suspend () -> Unit,
    ) {
        fun journal(line: SafeLine) = DriveCopyJournal.record(context, line)
        val skips = MoveSkips.load(context, rows, now)
        val mergeHeld = com.baba.callvault.data.merge.MergeGuard.heldPredicate(context)
        val candidates = rows.filter {
            it.localUri != null && it.driveUri != null && !RecordingCatalog.isSidecarFile(it.displayName) && !mergeHeld(it.displayName) &&
                ownership.classOf(it.displayName) == Ownership.OWN && !skips.skips(it.displayName) &&
                CloudCopyPolicy.mayGoToCloud(it.displayName) && !AfterCallPolicy.isHeldFile(it.displayName, held)
        }
        // The usage line's "N calls are still on this phone" (G16 §5.1, L3): display only, never read back as a candidate or a proof.
        MovePending.record(context, candidates.size)
        if (candidates.isEmpty()) return
        val folder = AppPreferences(context).getDriveFolderUri() ?: return
        val copier = copierFactory?.invoke(context) ?: DriveCopyClient(context, honorStop = false)
        try {
            val outcome = copier.call(DriveCopyProtocol.MSG_LIST, DriveCopyProtocol.listRequest(folder), CloudCopyPolicy.LIST_TIMEOUT_MS)
            val listing = (outcome as? DriveCopyClient.Outcome.Reply)?.let { DriveCopyProtocol.readListing(it.data) }
            if (listing == null) {
                UsbDebuggingEvents.record(context, SafeLine.of(DriveLines.CATCHUP_NO_LISTING))
                return
            }
            val listed = listing.names.indices.associate { listing.names[it] to (listing.uris[it] to listing.sizes[it]) }
            val (set, clear) = MoveSkips.sightings(candidates, listed.mapValues { it.value.second }) { it.localSizeBytes }
            RecordingCatalog.updateSightings(context, set, clear, now)
            val device = deviceForTest ?: MoveProof.RealDevice(context)
            val proofCandidates = candidates.mapNotNull { r ->
                val (driveUri, driveSize) = listed[r.displayName] ?: return@mapNotNull null
                val local = r.localUri!!.toUri()
                if (driveSize != r.localSizeBytes || FolderOverlap.isSameFile(context, local, driveUri)) return@mapNotNull null
                val baseline = com.baba.callvault.utils.runCatchingSuspend { device.reRead(local) }.getOrNull() ?: return@mapNotNull null
                if (baseline.first != driveSize) return@mapNotNull null
                MoveProof.Candidate(r.displayName, local, baseline.first, baseline.second, driveUri, driveSize, r.driveSeenEqualAt?.takeIf { r.displayName !in set })
            }
            val proof = MoveProof(
                context, copier, now = { now }, inCall = { CallGuard.shouldSkip(context, SafeLine.of(CallLines.GUARD_TRIGGER_DRIVE_PROOFS)) },
                stopped = isStopped, journal = ::journal,
                network = networkForTest ?: { com.baba.callvault.data.recordings.DrivePresencePass.Network.read(context) }, device = device,
            ).run(proofCandidates, onFirstProof)
            // GONE: the listing lied; the catch-up queues the upload (no Drive copy is recorded any more after a later presence pass).
            // GONE: the shared upload, through this copier, with no lookup and never a delete (round 2, C1).
            for (g in proof.gone) GoneUpload.upload(context, copier, g, folder, ::journal)
        } finally {
            copier.close()
        }
    }

    /** The sidecars in the device folder by name, read with one listing, only when a sidecar setting is on (R43); else empty. */
    private fun sidecarUris(context: Context, prefs: AppPreferences): Map<String, android.net.Uri> {
        if (!prefs.isWriteMetadataFileEnabled() && !prefs.isWriteTranscriptSidecarEnabled()) return emptyMap()
        val folder = prefs.getRecordingFolderUri() ?: return emptyMap()
        val listing = SafHelper.listChildren(context, folder) ?: return emptyMap()
        return listing.names.indices.filter { RecordingCatalog.isSidecarFile(listing.names[it]) }.associate { listing.names[it] to listing.uris[it] }
    }

    private fun routeSidecars(context: Context, recordingName: String, sidecars: Map<String, android.net.Uri>) {
        if (sidecars.isEmpty()) return
        val pairs = listOf(
            com.baba.callvault.system.interop.MetadataSidecar.sidecarNameFor(recordingName) to "application/json",
            TranscriptSidecar.sidecarNameFor(recordingName) to "text/markdown",
        )
        for ((name, mime) in pairs) {
            val uri = sidecars[name] ?: continue
            StorageRouter.routeSidecarUri(context, recordingName, name, uri, mime, fromCatchUp = true)
        }
    }

    private fun mimeOf(name: String): String = if (name.endsWith(".m4a", ignoreCase = true)) "audio/mp4" else "audio/ogg"
}
