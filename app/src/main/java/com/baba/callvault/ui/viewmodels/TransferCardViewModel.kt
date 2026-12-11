/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.baba.callvault.data.settings.DeletingSettings
import com.baba.callvault.system.settings.TransferSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The questions on a new phone (BabApps #431, G09-A): "Settings from your old phone were found. Use them?", then, when the
 * old phone's settings delete more than this phone's, a second question about exactly those. A view model of its own so the
 * Home view model, which many changes touch, stays out of it.
 */
class TransferCardViewModel(application: Application) : AndroidViewModel(application) {

    // Starts hidden and reads the state off the main thread: the check touches a preferences file and a snapshot file.
    private val _card = MutableStateFlow<TransferSnapshot.Card>(TransferSnapshot.Card.Hidden)
    val card: StateFlow<TransferSnapshot.Card> = _card.asStateFlow()

    init { refresh() }

    private fun refresh() {
        viewModelScope.launch(Dispatchers.IO) { _card.value = TransferSnapshot.card(getApplication()) }
    }

    /** Stage 1. The settings are written on the thread the rows write on, so no row can write between the read and the write. */
    fun use() {
        _card.value = TransferSnapshot.Card.Hidden
        viewModelScope.launch {
            val json = withContext(Dispatchers.IO) { TransferSnapshot.readSnapshot(getApplication()) }
            withContext(Dispatchers.Main.immediate) { TransferSnapshot.use(getApplication(), json) }
            refresh()
        }
    }

    fun dismiss() {
        _card.value = TransferSnapshot.Card.Hidden
        viewModelScope.launch(Dispatchers.IO) { TransferSnapshot.dismiss(getApplication()) }
    }

    /** Stage 2, "Use my old phone's": [shown] is what the card displayed; if a setting moved since, nothing is written and the card re-asks. */
    fun useDeleting(shown: List<DeletingSettings.Line>) {
        _card.value = TransferSnapshot.Card.Hidden
        viewModelScope.launch {
            val json = withContext(Dispatchers.IO) { TransferSnapshot.readSnapshot(getApplication()) }
            withContext(Dispatchers.Main.immediate) { TransferSnapshot.useDeleting(getApplication(), shown, json) }
            refresh()
        }
    }

    /** Stage 2, "Keep this phone's". */
    fun keepThisPhone() {
        _card.value = TransferSnapshot.Card.Hidden
        viewModelScope.launch(Dispatchers.IO) { TransferSnapshot.keepThisPhone(getApplication()) }
    }

    fun noticeSeen() {
        _card.value = TransferSnapshot.Card.Hidden
        viewModelScope.launch(Dispatchers.IO) { TransferSnapshot.noticeSeen(getApplication()) }
    }
}
