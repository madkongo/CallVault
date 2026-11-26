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
import com.baba.callvault.system.settings.TransferSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The one question on a new phone: "Settings from your old phone were found. Use them?" (BabApps #431). A view model of its own so
 * the Home view model, which many changes touch, stays out of it.
 */
class TransferCardViewModel(application: Application) : AndroidViewModel(application) {

    // Starts hidden and reads the state off the main thread: the check touches a preferences file and a snapshot file.
    private val _offered = MutableStateFlow(false)
    val offered: StateFlow<Boolean> = _offered.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) { _offered.value = TransferSnapshot.isOfferPending(application) }
    }

    fun use() {
        _offered.value = false
        viewModelScope.launch(Dispatchers.IO) { TransferSnapshot.use(getApplication()) }
    }

    fun dismiss() {
        _offered.value = false
        viewModelScope.launch(Dispatchers.IO) { TransferSnapshot.dismiss(getApplication()) }
    }
}
