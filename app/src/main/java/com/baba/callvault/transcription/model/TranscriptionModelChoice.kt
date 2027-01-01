/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.transcription.model

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.TranscriptionLanguageChoice
import java.io.File

/** Which speech model runs, from what is stored and what is on the phone. The rules themselves are [TranscriptionModelOffer]'s. */
object TranscriptionModelChoice {

    /** The model of a run whose own language is [chosen] (encoded as in its request; null: the setting's). */
    fun forRun(context: Context, prefs: AppPreferences, chosen: String?): TranscriptionModel {
        val setting = prefs.getTranscriptionLanguage()
        val id = TranscriptionModelOffer.runId(
            storedId = prefs.getStoredTranscriptionModelId() ?: TranscriptionModel.DEFAULT.id,
            settingLanguage = setting,
            language = TranscriptionLanguageChoice.resolve(chosen = chosen, setting = setting),
            installedIds = ModelRepository.installedModels(context).mapTo(HashSet()) { it.id },
        )
        return TranscriptionModel.fromId(id) ?: TranscriptionModel.DEFAULT
    }

    /** Starts a new install on TinyASR; changes nothing for anyone else. See [TranscriptionModelOffer.firstRunId]. */
    fun settleFirstRun(prefs: AppPreferences, modelsDir: File) {
        TranscriptionModelOffer.firstRunId(prefs.getStoredTranscriptionModelId(), ModelRepository.hasWhisperFile(modelsDir))
            ?.let(prefs::setTranscriptionModelId)
    }
}
