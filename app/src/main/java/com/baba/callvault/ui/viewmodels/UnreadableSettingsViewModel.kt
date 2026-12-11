/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.settings.FreezeLift
import com.baba.callvault.data.settings.FreezeWindowEnv
import com.baba.callvault.data.settings.FreezeWindowJudge
import com.baba.callvault.data.settings.SettingsCardActions
import com.baba.callvault.data.settings.StoredSettingsCheck
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Home card for settings this version could not read, and for the paused backups and clean-up (G09-A H1 + F2). The state is
 * derived from the stored values on every refresh; a tap writes through [SettingsCardActions] on the main thread (the one the
 * rows write on) and then re-derives, so a retry is harmless and nothing can go stale.
 */
class UnreadableSettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(SettingsCardActions.State(emptyList(), null))
    val state: StateFlow<SettingsCardActions.State> = _state.asStateFlow()

    private val _judgement = MutableStateFlow<FreezeWindowJudge.Judgement?>(null)

    /** The window's calls sorted by the list as it reads now; null until judged, or when the list still cannot be read. */
    val judgement: StateFlow<FreezeWindowJudge.Judgement?> = _judgement.asStateFlow()

    private val _writeFailed = MutableStateFlow(false)

    /** The last tap could not be saved and nothing changed; cleared by the next tap. */
    val writeFailed: StateFlow<Boolean> = _writeFailed.asStateFlow()

    init { refresh() }

    /** Re-reads the stored values now and returns what the card derives from them (the dialog host decides on it before it opens). */
    suspend fun refreshNow(): SettingsCardActions.State = withContext(Dispatchers.IO) {
        val fresh = runCatchingSuspend { SettingsCardActions.read(AppPreferences(getApplication()).rawValues(), Build.VERSION.SDK_INT) }
            .getOrDefault(_state.value)
        _state.value = fresh
        fresh
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            _state.value = runCatchingSuspend { SettingsCardActions.read(AppPreferences(getApplication()).rawValues(), Build.VERSION.SDK_INT) }
                .getOrDefault(_state.value)
        }
    }

    /** Sorts the calls the window covers (start in [since]..[until]; catalog plus waiting files) with the filters as stored now. */
    fun judge(since: Long, until: Long?) {
        viewModelScope.launch(Dispatchers.Default) {
            val context = getApplication<Application>()
            _judgement.value = runCatchingSuspend {
                val filters = FreezeWindowJudge.filtersOf(AppPreferences(context).rawValues()) ?: return@runCatchingSuspend null
                val calls = (FreezeWindowEnv.calls(context) ?: return@runCatchingSuspend null)
                    .filter { c -> c.startedAtMs?.let { FreezeWindowJudge.inWindow(it, since, until) } ?: false }
                FreezeWindowJudge.judge(calls, filters, FreezeWindowEnv.matcher(context), FreezeWindowEnv.isKnownContact(context))
            }.getOrNull()
        }
    }

    fun use(item: StoredSettingsCheck.Unreadable) = act { prefs -> SettingsCardActions.use(prefs, item) }

    fun keep(item: StoredSettingsCheck.Unreadable) = act { prefs -> SettingsCardActions.keep(prefs, item.key) }

    fun recordEveryone() = act(lift = true) { prefs -> SettingsCardActions.recordEveryone(prefs) }

    fun keepAll() = act(lift = true) { prefs -> SettingsCardActions.keepAll(prefs) }

    fun resumeCorrupt() = act { prefs -> SettingsCardActions.resumeCorrupt(prefs) }

    private fun act(lift: Boolean = false, write: (AppPreferences) -> Boolean) {
        viewModelScope.launch {
            val prefs = AppPreferences(getApplication())
            _writeFailed.value = !withContext(Dispatchers.Main.immediate) { attempt(prefs, write) }
            if (lift) withContext(Dispatchers.IO) { FreezeLift.finishIfOwed(getApplication()) }
            refresh()
        }
    }

    /** The write on the main thread (the one the rows write on); a throw is a write that did not happen, and the card re-derives. */
    private fun attempt(prefs: AppPreferences, write: (AppPreferences) -> Boolean): Boolean = runCatching { write(prefs) }.getOrDefault(false)
}
