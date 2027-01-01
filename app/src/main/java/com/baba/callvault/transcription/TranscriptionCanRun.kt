/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.work.NetworkType
import androidx.work.WorkInfo
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.transcription.model.DownloadNetworkChoice
import com.baba.callvault.transcription.model.ModelDownloadFailures
import com.baba.callvault.transcription.model.ModelDownloadWorker
import com.baba.callvault.transcription.model.ModelTransferWorker
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.transcription.model.TranscriptionModelChoice
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * Whether queued transcription work can make progress now, or which cause only the user can end (G10-F r2, G-M1). The same
 * call the worker makes ([TranscriptionEngineChoice.choose], TranscriptionWorker), so this never disagrees with what a run would
 * do. Blocked: no speech model on the phone and none arriving (the worker retries MODEL_MISSING for ever), a download that is
 * stalled (r4 R3-M1: retrying after a failure, or Wi-Fi only while the phone is off Wi-Fi), or a cloud service with no key or
 * consent (a sweep does nothing). Reads a file stat, the key store, the connectivity service and WorkManager: off the main thread.
 */
object TranscriptionCanRun {

    enum class Blocker(val line: String, val template: LibraryLines) {
        MODEL_MISSING("speech model missing", LibraryLines.BLOCKER_MODEL_MISSING),
        MODEL_DOWNLOAD_WAITING_FOR_WIFI("speech model download waiting for Wi-Fi", LibraryLines.BLOCKER_MODEL_DOWNLOAD_WIFI),
        MODEL_DOWNLOAD_RETRYING("speech model download retrying after a failure", LibraryLines.BLOCKER_MODEL_DOWNLOAD_RETRY),
        CLOUD_NOT_SET_UP("cloud service not set up", LibraryLines.BLOCKER_CLOUD_NOT_SET_UP),
    }

    /** What a check found. Only [Ready] ends a hold; [Arriving] and [Unknown] keep work held without claiming either way. */
    sealed interface Answer {
        /** A run of this shape would start now. */
        data object Ready : Answer
        /** The speech model is not there yet, but its download or import is making progress (r3 L2, r4 R3-M1). */
        data object Arriving : Answer
        /** The check could not be made (it threw, or WorkManager did not answer): keep, and say nothing. */
        data object Unknown : Answer
        data class Blocked(val blocker: Blocker) : Answer
    }

    /** How the selected model's download and import work stands (r4 R3-M1). */
    enum class Arrival { ARRIVING, WAITING_FOR_WIFI, RETRYING, NONE }

    /** One unique work item of a model's download or import, as WorkInfo shows it. */
    data class ModelWork(val state: WorkInfo.State, val attempts: Int, val network: NetworkType)

    /** Whether the phone is on an unmetered network now; null when it cannot be read. A test seam. */
    @VisibleForTesting
    @Volatile
    internal var onUnmeteredNow: (Context) -> Boolean? = { DownloadNetworkChoice.onUnmeteredNow(it) }

    /** Null when a run of this shape can progress (or the check cannot be made); else what blocks it. */
    fun blocker(context: Context, isNamedRun: Boolean = false, service: TranscriptionService? = null): Blocker? =
        (check(context, isNamedRun, service) as? Answer.Blocked)?.blocker

    /**
     * [isNamedRun] as the worker passes it, [service] the run's own engine (a Transcribe again's), null for the setting, and
     * [language] the run's own as its request carries it, which decides the model as it does for the worker.
     */
    fun check(
        context: Context, isNamedRun: Boolean = false, service: TranscriptionService? = null, language: String? = null,
    ): Answer = runCatching {
        val prefs = AppPreferences(context)
        val model = TranscriptionModelChoice.forRun(context, prefs, language)
        when (TranscriptionEngineChoice.choose(context, prefs, model, isNamedRun, serviceOverride = service)) {
            is TranscriptionEngineChoice.Run -> Answer.Ready
            TranscriptionEngineChoice.WaitForModel -> waitingForModel(context, model)
            TranscriptionEngineChoice.CloudNotSetUp -> Answer.Blocked(Blocker.CLOUD_NOT_SET_UP)
        }
    }.getOrElse { Answer.Unknown }

    private fun waitingForModel(context: Context, model: TranscriptionModel): Answer {
        fun work(name: String): List<ModelWork>? = TranscriptionWorkList.byUniqueName(context, name)
            ?.map { ModelWork(it.state, it.runAttemptCount, it.constraints.requiredNetworkType) }
        val download = work(ModelDownloadWorker.workNameFor(model)) ?: return Answer.Unknown
        val import = work(ModelTransferWorker.importWorkName(model)) ?: return Answer.Unknown
        val live = (download + import).filterNot { it.state.isFinished }
        // Asked only when it decides something: a queued Wi-Fi-only request.
        val unmetered = if (live.any { it.network == NetworkType.UNMETERED }) onUnmeteredNow(context) else null
        return when (arrival(download + import, ModelDownloadFailures.read(context, model.id), unmetered)) {
            Arrival.ARRIVING -> Answer.Arriving
            Arrival.WAITING_FOR_WIFI -> Answer.Blocked(Blocker.MODEL_DOWNLOAD_WAITING_FOR_WIFI)
            Arrival.RETRYING -> Answer.Blocked(Blocker.MODEL_DOWNLOAD_RETRYING)
            Arrival.NONE -> Answer.Blocked(Blocker.MODEL_MISSING)
        }
    }

    /** Attempts after which a download with no recorded cause counts as retrying (the first can be Android stopping the worker). */
    internal const val RETRYING_ATTEMPTS = 2

    /**
     * Arriving only while the work can progress (r4 R3-M1, Q35b): RUNNING, or queued on its first attempt with no recorded failure
     * ([lastFailure], the worker's committed cause) and, for a Wi-Fi-only request, the phone not positively off Wi-Fi
     * ([onUnmeteredNow] false; unread counts as there, which keeps and claims nothing). A retry or a recorded failure is RETRYING
     * (the worker retries without a cap, so it may never finish; one attempt that Android stopped, with no cause recorded, is not
     * yet a retry: [RETRYING_ATTEMPTS]); Wi-Fi only while off Wi-Fi is WAITING_FOR_WIFI. Finished work
     * (a failure, a cancel) is NONE. One arriving item (a download or an import) is enough.
     */
    internal fun arrival(work: List<ModelWork>, lastFailure: ModelDownloadFailures.Kind?, onUnmeteredNow: Boolean?): Arrival {
        val each = work.filterNot { it.state.isFinished }.map { item ->
            when {
                item.state == WorkInfo.State.RUNNING -> Arrival.ARRIVING
                item.attempts >= RETRYING_ATTEMPTS || lastFailure != null -> Arrival.RETRYING
                item.network == NetworkType.UNMETERED && onUnmeteredNow == false -> Arrival.WAITING_FOR_WIFI
                else -> Arrival.ARRIVING
            }
        }
        return when {
            Arrival.ARRIVING in each -> Arrival.ARRIVING
            Arrival.RETRYING in each -> Arrival.RETRYING
            Arrival.WAITING_FOR_WIFI in each -> Arrival.WAITING_FOR_WIFI
            else -> Arrival.NONE
        }
    }
}
