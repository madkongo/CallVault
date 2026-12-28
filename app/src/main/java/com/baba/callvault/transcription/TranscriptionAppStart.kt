/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.work.WorkInfo
import com.baba.callvault.BuildConfig
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.data.recordings.DriveTempCopy
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.UUID

/**
 * The transcription queue's app-start pass, on the existing release thread (G10 §3.7 order, r3 R3-1):
 * 1. the deferral-counter prune (and the rename-forwarding and pass-checkpoint prunes);
 * 2. [TranscriptionQueue.releaseStaleWork];
 * 3. the 2.5.1 work line, once per upgrade (§3.10);
 * 4. the model holds of deleted recordings are dropped (#576 L2), then the held runs (G10-C §4.2): what no longer yields is released, the rest re-armed (a process death missed its event);
 * 5. the app-start kick (§3.9), which then reads deferral counts the prune kept for every live request.
 * Each step on its own: a failure in one never skips the next. Blocking; off the main thread only.
 */
internal object TranscriptionAppStart {

    private const val TAG = "CV:TranscriptionAppStart"

    /** Returns how many stale rows were released. */
    suspend fun run(context: Context): Int {
        runCatchingSuspend { RenameForwarding.prune(context) }
            .onFailure { AppLogger.w(TAG, "Pruning the rename forwarding failed: ${it.javaClass.simpleName}") }
        runCatchingSuspend { PassCheckpoint.prune(context) }
            .onFailure { AppLogger.w(TAG, "Pruning the pass checkpoints failed: ${it.javaClass.simpleName}") }
        // The downloaded Drive copies of taps (G10 §7.5, M13): none belongs to a run of a fresh process, except one that already began.
        runCatchingSuspend { DriveTempCopy.pruneAll(context, EngineRuns.snapshot().map { it.id }.toSet()) }
            .onFailure { AppLogger.w(TAG, "Pruning the downloaded Drive copies failed: ${it.javaClass.simpleName}") }
        runCatchingSuspend { pruneDeferrals(context) }
            .onFailure { AppLogger.w(TAG, "Pruning the deferral counts failed: ${it.javaClass.simpleName}") }
        val released = runCatchingSuspend { TranscriptionQueue.releaseStaleWork(context) }
            .getOrElse { AppLogger.w(TAG, "Releasing stale transcription rows failed: ${it.javaClass.simpleName}"); 0 }
        runCatchingSuspend { LegacyTranscriptionWork.reportOnce(context) }
            .onFailure { AppLogger.w(TAG, "Reading the 2.5.1 work failed: ${it.javaClass.simpleName}") }
        // The holds of calls deleted meanwhile go BEFORE the release: otherwise a ready engine queues a run for a call that is gone, and the
        // prune that the kick makes afterwards finds nothing left to drop (BabApps #576 L2).
        runCatchingSuspend { TranscriptionHolds.pruneDeletedModelHolds(context) }
            .onFailure { AppLogger.w(TAG, "Dropping the holds of deleted recordings failed: ${it.javaClass.simpleName}") }
        runCatchingSuspend { TranscriptionHolds.onAppStart(context) }
            .onFailure { AppLogger.w(TAG, "The app-start held-run check failed: ${it.javaClass.simpleName}") }
        // A different installed model cannot release a hold for the selected model. A partial log cannot prove absence.
        runCatchingSuspend {
            // A first hold can arrive after the snapshot. Keep its tellOnce behind the stale clear.
            synchronized(ModelWaitingNotice) {
                val noModelHold = ModelHoldLog.readWhole(context) != null &&
                    TranscriptionParking.all(context).none { it.holdReason == TranscriptionParking.HoldReason.MODEL }
                val selected = TranscriptionModel.fromId(AppPreferences(context).getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT
                if (noModelHold || ModelRepository.isInstalled(context, selected)) {
                    ModelWaitingNotice.clearStaleMark(context)
                }
            }
        }
            .onFailure { AppLogger.w(TAG, "The model notice mark check failed: ${it.javaClass.simpleName}") }
        runCatchingSuspend { TranscriptionKick.kick(context, TranscriptionKick.Reason.APP_START) }
            .onFailure { AppLogger.w(TAG, "The app-start kick failed: ${it.javaClass.simpleName}") }
        return released
    }

    /**
     * Drops the deferral entries (and their cached SIM verdicts) of work that is finished or unknown (§3.7, N2-149), the
     * summaries' `summary:<id>` entries included (r3 R3-1). Two bounded reads, the transcription work and the summary work;
     * either UNREAD prunes nothing (a stale count only lowers the cloud retry budget's count of deferrals).
     */
    fun pruneDeferrals(context: Context): Int {
        fun List<WorkInfo>.liveIds() = filterNot { it.state.isFinished }.mapTo(mutableSetOf<UUID>()) { it.id }
        val pruned = TranscriptionDeferrals.prune(context) {
            val work = TranscriptionWorkList.byTag(context, TranscriptionScheduler.TAG_RUN)
            val summaries = TranscriptionWorkList.byTag(context, com.baba.callvault.summary.SummaryScheduler.TAG_ALL)
            if (work == null || summaries == null) {
                AppLogger.i(TAG, "Deferral counts kept: the work list could not be read")
                null
            } else work.liveIds() to summaries.liveIds()
        }
        if (pruned > 0) AppLogger.i(TAG, "Pruned $pruned deferral entr(ies) of finished or unknown work")
        return pruned
    }
}

/**
 * Work queued by 2.5.1 (G10 §3.10, M1). WorkManager cannot add tags to it or show its inputs, so it is only counted, once
 * per upgrade, on an always-on line; it drains on its own back-off and §3.4 keeps every row while it waits.
 */
@DurablePrefs(offMain = "TranscriptionAppStart.run runs on the app-start release thread")
internal object LegacyTranscriptionWork {

    private const val FILE = "cv_transcription_legacy"
    private const val KEY_CHECKED = "checked_version"

    /** The 2.5.1 summary chain (SummaryScheduler.WORK_NAME); read only. */
    private const val LEGACY_SUMMARY_WORK = "cv_summary_now"

    /** Test seam: the version a check is recorded against. */
    @androidx.annotation.VisibleForTesting
    internal var versionCode: () -> Int = { BuildConfig.VERSION_CODE }

    /** Returns the line it wrote, or null (nothing found, already checked, or unread). */
    fun reportOnce(context: Context): String? {
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val version = versionCode()
        if (prefs.getInt(KEY_CHECKED, -1) == version) return null
        val run = TranscriptionWorkList.byTag(context, TranscriptionScheduler.TAG_RUN) ?: return null
        val taps = TranscriptionWorkList.byUniqueName(context, TranscriptionScheduler.MANUAL_WORK_NAME) ?: return null
        val summaries = TranscriptionWorkList.byUniqueName(context, LEGACY_SUMMARY_WORK) ?: return null
        val retry = TranscriptionWorkList.byUniqueName(context, TranscriptionScheduler.SWEEP_RETRY_WORK_NAME) ?: return null
        fun List<WorkInfo>.legacy() = filter { !it.state.isFinished && !TranscriptionTags.parse(it.tags).isTagged }
        val tapIds = taps.legacy().mapTo(mutableSetOf()) { it.id }
        val retryIds = retry.legacy().mapTo(mutableSetOf()) { it.id }
        val afterCall = run.legacy().count {
            it.id !in tapIds && it.id !in retryIds && TranscriptionScheduler.TAG_PERIODIC !in it.tags
        }
        val summary = summaries.count { !it.state.isFinished && it.tags.none { tag -> tag.startsWith("cv_summary_all") } }
        val line = if (tapIds.size + afterCall + summary > 0) {
            val found = SafeLine.of(LibraryLines.LEGACY_WORK_FOUND, Arg.count(tapIds.size), Arg.count(afterCall), Arg.count(summary))
            CallEndLog.record(context, found)
            found
        } else null
        prefs.edit().putInt(KEY_CHECKED, version).commit()
        return line?.render()
    }
}
