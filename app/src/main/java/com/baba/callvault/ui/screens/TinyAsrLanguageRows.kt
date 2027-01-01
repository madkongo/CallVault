/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.ui.common.ModelDownloadState
import com.baba.callvault.ui.common.TranscriptionLabels
import com.baba.callvault.ui.common.TranscriptionLanguagePicker
import com.baba.callvault.ui.common.rememberModelDownloadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The download rows ([rows]) of [selected]; but with TinyASR and auto-detect, where one model is not enough, of the language
 * picked here, under a line naming every language already on the phone. Shared by Settings and the setup wizard.
 *
 * @param language The pinned language, null meaning auto-detect.
 */
@Composable
internal fun TinyAsrLanguagesOr(
    selected: TranscriptionModel,
    language: String?,
    updateTrigger: Int,
    rows: @Composable (TranscriptionModel) -> Unit,
) {
    if (!selected.isTinyAsr || language != null) {
        rows(selected)
        return
    }
    // The phone's own language first: the likeliest one to be wanted.
    var picked by rememberSaveable {
        mutableStateOf(AppPreferences.DefaultsValue.TRANSCRIPTION_LANGUAGE ?: selected.tinyAsrLanguages.orEmpty().first())
    }
    val model = TranscriptionModel.tinyAsrFor(picked) ?: selected
    val state by rememberModelDownloadState(model, refreshKey = updateTrigger)
    val context = LocalContext.current
    // Read again when the picked language finishes downloading or is deleted, not only when a setting changes.
    val installed by produceState(emptyList<TranscriptionModel>(), updateTrigger, state is ModelDownloadState.Installed) {
        value = withContext(Dispatchers.IO) { ModelRepository.installedModels(context).filter { it.isTinyAsr } }
    }
    Column {
        if (installed.isNotEmpty()) {
            val names = TranscriptionLabels.sortLanguageOptions(
                installed.flatMap { it.tinyAsrLanguages.orEmpty() }.map { it to stringResource(TranscriptionLabels.languageOf(it)) }
            )
            HintText(
                stringResource(R.string.transcription_tinyasr_on_phone, names.joinToString(stringResource(R.string.list_separator)) { it.second })
            )
        }
        DropdownRow {
            TranscriptionLanguagePicker(
                label = stringResource(R.string.transcription_tinyasr_language_to_download),
                selectedKey = picked,
                onSelected = { picked = it },
                modelId = model.id,
                isCloud = false,
                withAuto = false,
            )
        }
        rows(model)
    }
}
