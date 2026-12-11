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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.voip.IdentityReadability
import com.baba.callvault.data.voip.SkippedAppCalls
import com.baba.callvault.data.voip.VoipAppPolicy
import com.baba.callvault.services.recording.VoipAppLabels
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The Home rows about app calls that were not recorded on purpose (G03-A, BabApps #433 comment 1, §2.3 and §2.6):
 * "Not recorded: <App> is switched off for recording" with Turn on and Keep off, and the one-time note on a phone where
 * the capture owner cannot be read. A view model of its own so the Home view model stays out of it. Every read and write
 * is off the main thread.
 */
class SkippedAppCallsCardViewModel(application: Application) : AndroidViewModel(application) {

    data class Row(val pkg: String, val label: String)

    private val _rows = MutableStateFlow<List<Row>>(emptyList())
    val rows: StateFlow<List<Row>> = _rows.asStateFlow()

    private val _showUnreadable = MutableStateFlow(false)
    val showUnreadable: StateFlow<Boolean> = _showUnreadable.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            _rows.value = runCatchingSuspend {
                SkippedAppCalls.rows(app, System.currentTimeMillis()).map { Row(it.pkg, VoipAppLabels.labelFor(app, it.pkg) ?: it.pkg) }
            }.getOrDefault(emptyList())
            _showUnreadable.value = runCatchingSuspend {
                IdentityReadability.shouldShowRow(app, AppPreferences(app).getVoipExcludedPackages().isNotEmpty())
            }.getOrDefault(false)
        }
    }

    /** Turn on: the app is recorded again; its row goes. */
    fun turnOn(pkg: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val prefs = AppPreferences(app)
            prefs.setVoipExcludedPackages(VoipAppPolicy.withRecording(prefs.getVoipExcludedPackages(), pkg, true))
            SkippedAppCalls.onSwitchChanged(app, pkg)
            refresh()
        }
    }

    /** Keep off: the row goes and stays away for this app until its switch is changed. */
    fun keepOff(pkg: String) {
        viewModelScope.launch(Dispatchers.IO) {
            SkippedAppCalls.keepOff(getApplication(), pkg)
            refresh()
        }
    }

    fun dismissUnreadable() {
        viewModelScope.launch(Dispatchers.IO) {
            IdentityReadability.dismiss(getApplication())
            refresh()
        }
    }
}
