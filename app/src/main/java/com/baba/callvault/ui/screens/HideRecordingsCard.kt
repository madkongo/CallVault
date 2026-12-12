/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.R
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.system.storage.HideRecordingsDefault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** E1 (owner, 2026-12-08): the one-time "Hide recordings from other apps?" card for installs that had the setting off. */
class HideRecordingsCardViewModel(application: Application) : AndroidViewModel(application) {
    private val _shown = MutableStateFlow(false)
    val shown: StateFlow<Boolean> = _shown.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) { _shown.value = HideRecordingsDefault.suggestionShown(getApplication()) }
    }

    fun turnOn() = answer { HideRecordingsDefault.accept(it) }

    fun notNow() = answer { HideRecordingsDefault.decline(it) }

    private fun answer(block: (Application) -> Unit) {
        _shown.value = false
        viewModelScope.launch(Dispatchers.IO) { block(getApplication()) }
    }
}

@Composable
internal fun HideRecordingsCard(model: HideRecordingsCardViewModel = viewModel()) {
    val shown by model.shown.collectAsStateWithLifecycle()
    if (!shown) return
    CvCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.hide_recordings_suggest_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.hide_recordings_suggest_text), style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = model::turnOn) { Text(stringResource(R.string.hide_recordings_suggest_turn_on)) }
                TextButton(onClick = model::notNow) { Text(stringResource(R.string.hide_recordings_suggest_not_now)) }
            }
        }
    }
}
