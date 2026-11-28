/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.transcription.model.TranscriptionModel

/**
 * Whether queued transcription work can make progress now, or which cause only the user can end (G10-F r2, G-M1). The same
 * call the worker makes ([TranscriptionEngineChoice.choose], TranscriptionWorker), so this never disagrees with what a run would
 * do: no speech model on the phone and none being downloaded or imported (the worker retries MODEL_MISSING for ever), or a cloud
 * service with no key or consent (a sweep does nothing). Reads a file stat, the key store and WorkManager: call it off the main thread.
 */
object TranscriptionCanRun {

    enum class Blocker(val line: String) {
        MODEL_MISSING("speech model missing"),
        CLOUD_NOT_SET_UP("cloud service not set up"),
    }

    /**
     * Null when a run of this shape would start: [isNamedRun] as the worker passes it, [service] the run's own engine (a
     * Transcribe again's), null for the setting.
     */
    fun blocker(context: Context, isNamedRun: Boolean = false, service: TranscriptionService? = null): Blocker? {
        val prefs = AppPreferences(context)
        val model = TranscriptionModel.fromId(prefs.getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT
        return when (TranscriptionEngineChoice.choose(context, prefs, model, isNamedRun, serviceOverride = service)) {
            is TranscriptionEngineChoice.Run -> null
            // A download or import of that model under way is progress (r3 L2): the model is coming, so held work stays held.
            TranscriptionEngineChoice.WaitForModel -> if (modelArriving(context, model)) null else Blocker.MODEL_MISSING
            TranscriptionEngineChoice.CloudNotSetUp -> Blocker.CLOUD_NOT_SET_UP
        }
    }

    /**
     * Whether a download or an import of [model] is queued or running. Unread (null) counts as arriving: the answer that keeps a
     * device copy and claims no cause. Two bounded WorkManager reads (5 s each).
     */
    private fun modelArriving(context: Context, model: TranscriptionModel): Boolean {
        fun live(name: String): Boolean = TranscriptionWorkList.byUniqueName(context, name)?.any { !it.state.isFinished } ?: true
        return live(com.baba.callvault.transcription.model.ModelDownloadWorker.workNameFor(model)) ||
            live(com.baba.callvault.transcription.model.ModelTransferWorker.importWorkName(model))
    }
}
