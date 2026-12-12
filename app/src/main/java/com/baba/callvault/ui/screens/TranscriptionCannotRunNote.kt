/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import androidx.work.WorkManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.TranscriptionCanRun
import com.baba.callvault.transcription.model.ModelDownloadWorker
import com.baba.callvault.transcription.model.ModelTransferWorker
import com.baba.callvault.transcription.model.TranscriptionModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * The red "Transcription can't run" note under the mode note (G10-F r2 G-M1), kept true while the screen is open (r3, R2-M1): it
 * is read again whenever the selected speech model's download or import work changes (a download that finishes installs the
 * model with no other signal to Settings), and on every [resumes] (a cloud key or consent set up on another screen). Every read
 * (preferences, the model file, the key store) runs on IO. Emits the warning's string, or null for none.
 */
internal object TranscriptionCannotRunNote {

    @OptIn(ExperimentalCoroutinesApi::class)
    fun flow(context: Context, resumes: Flow<Unit>): Flow<Int?> {
        val app = context.applicationContext
        val workManager = WorkManager.getInstance(app)
        return flow { emit(TranscriptionModel.fromId(AppPreferences(app).getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT) }
            .flatMapLatest { model ->
                combine(
                    workManager.getWorkInfosForUniqueWorkFlow(ModelDownloadWorker.workNameFor(model)),
                    workManager.getWorkInfosForUniqueWorkFlow(ModelTransferWorker.importWorkName(model)),
                    resumes.onStart { emit(Unit) },
                ) { download, import, _ -> download.map { it.state } to import.map { it.state } }
            }
            .map {
                val prefs = AppPreferences(app)
                transcriptionCannotRunNoteRes(TranscriptionCanRun.blocker(app), prefs.getStorageTarget(), prefs.getTranscriptionMode())
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
    }
}
