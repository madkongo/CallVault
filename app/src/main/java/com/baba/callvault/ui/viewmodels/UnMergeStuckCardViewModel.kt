/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.ui.common.UnMergeParked
import com.baba.callvault.ui.common.UnMergeUnseen
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The Home card of an un-merge the automatic resume gave up on (BabApps #582, round 4). It reads the parked journals, so it shows for as long
 * as one exists, whatever the state of the notification, and goes when the un-merge ends or its merged call is deleted. "Try again" runs the
 * person's own un-merge (not held back by a call, not counted as an automatic attempt); a failure leaves the journal parked and the card there.
 */
class UnMergeStuckCardViewModel(application: Application) : AndroidViewModel(application) {

    private val _stuck = MutableStateFlow<List<UnMergeParked.Item>>(emptyList())
    internal val stuck: StateFlow<List<UnMergeParked.Item>> = _stuck.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) { _stuck.value = UnMergeParked.list(getApplication()) }
    }

    /** Runs the un-merge of [mergedName] again, on the process scope; the card is read again when it ends. */
    fun retry(mergedName: String) {
        val app = getApplication<Application>()
        CallEndLog.record(app, SafeLine.of(UnMergeLines.RETRY_FROM_HOME))
        launchUnMerge(app, mergedName, viewModelScope, refresh = ::refresh, onPartProgress = { _, _ -> }) { failure ->
            Toast.makeText(app, LocalizedContext.of(app).getString(UnMergeUnseen.messageFor(failure)), Toast.LENGTH_LONG).show()
            refresh()
        }
    }
}
