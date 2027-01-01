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

    /** The id of the model in force for a stored choice and a [language] (null: auto-detect). */
    fun idInForce(context: Context, storedId: String, language: String?): String =
        // The disk matters for auto-detect alone; every other answer is in the arguments.
        TranscriptionModelOffer.effectiveId(storedId, language, if (language == null) onPhone(ModelRepository.modelsDir(context)) else emptySet())

    /** The model of a run whose own language is [chosen] (encoded as in its request; null: the setting's). */
    fun forRun(context: Context, prefs: AppPreferences, chosen: String?): TranscriptionModel {
        val language = TranscriptionLanguageChoice.resolve(chosen = chosen, setting = prefs.getTranscriptionLanguage())
        val id = idInForce(context, prefs.getStoredTranscriptionModelId() ?: TranscriptionModel.DEFAULT.id, language)
        return TranscriptionModel.fromId(id) ?: TranscriptionModel.DEFAULT
    }

    /** The TinyASR files that are here or, when none is complete, on their way: a run waiting for one then waits for that one. */
    private fun onPhone(dir: File): Set<String> {
        val files = TranscriptionModel.entries.filter { it.isTinyAsr }
        return files.filter { ModelRepository.isInstalled(dir, it) }
            .ifEmpty { files.filter { ModelRepository.partFileFor(dir, it).isFile } }
            .mapTo(HashSet()) { it.id }
    }

    /** Starts a new install on TinyASR; changes nothing for anyone else. See [TranscriptionModelOffer.firstRunId]. */
    fun settleFirstRun(prefs: AppPreferences, modelsDir: File) {
        TranscriptionModelOffer.firstRunId(prefs.getStoredTranscriptionModelId(), ModelRepository.hasWhisperFile(modelsDir))
            ?.let(prefs::setTranscriptionModelId)
    }
}
