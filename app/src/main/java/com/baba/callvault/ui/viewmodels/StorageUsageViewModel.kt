/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.ui.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.baba.callvault.system.storage.StorageUsage
import com.baba.callvault.system.storage.StorageUsageReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The storage section's usage line (G16 §5.1, #376): read on IO each time the section opens or a setting changes, never cached. Null
 * while reading and when the catalog cannot be read: the row is then hidden ([StorageUsageReader] writes the always-on line).
 */
class StorageUsageViewModel(application: Application) : AndroidViewModel(application) {

    private val _usage = MutableStateFlow<StorageUsage?>(null)
    val usage: StateFlow<StorageUsage?> = _usage.asStateFlow()

    /** Two refreshes can overlap (updateTrigger changes): the newer read wins, whichever finishes last. */
    private val latest = LatestOnly<StorageUsage?> { _usage.value = it }

    fun refresh() {
        val token = latest.start()
        viewModelScope.launch(Dispatchers.IO) {
            latest.finish(token, StorageUsageReader.read(getApplication()))
        }
    }
}
