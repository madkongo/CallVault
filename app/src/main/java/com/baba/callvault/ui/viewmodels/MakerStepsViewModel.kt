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
import com.baba.callvault.system.phone.MakerBackgroundScreens
import com.baba.callvault.system.phone.MakerStepsTip
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The Home tip for the maker's background steps (G08-C, W3-G08 §4.1). A view model of its own so the Home view model stays out of it. The
 * probe and the answer store are read off the main thread; an answer hides the tip at once and is committed after, and a failed commit
 * (told in the log) only means the tip shows again at the next launch.
 */
class MakerStepsViewModel(application: Application) : AndroidViewModel(application) {

    data class Tip(val screen: MakerBackgroundScreens.MakerScreen?, val show: Boolean)

    /** Set the moment the user answers: a refresh that was already reading the store can never bring the tip back (G08-C race). */
    @Volatile private var answered = false

    private val _tip = MutableStateFlow(Tip(null, false))
    val tip: StateFlow<Tip> = _tip.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            // An unknown probe or an unreadable answer gives no tip: nothing here may nag on a guess.
            val read = runCatchingSuspend {
                val screen = MakerBackgroundScreens.resolve(app)
                Tip(screen, MakerStepsTip.shouldShow(app, screen != null))
            }.getOrDefault(Tip(null, false))
            _tip.value = settle(read)
            // An answer that landed between the line above and this one hid the tip before it was overwritten: hide it again.
            if (answered) _tip.value = _tip.value.copy(show = false)
        }
    }

    /** [read] as it may show now: never shown again once the user has answered in this view model. */
    internal fun settle(read: Tip): Tip = if (answered) read.copy(show = false) else read

    /** "Done": the user has done the steps. */
    fun done() = answer { MakerStepsTip.confirm(it) }

    /** "Not now": hidden for this install; the Settings row stays. */
    fun notNow() = answer { MakerStepsTip.notNow(it) }

    private fun answer(write: (Application) -> Boolean) {
        answered = true
        _tip.value = _tip.value.copy(show = false)
        viewModelScope.launch(Dispatchers.IO) { runCatchingSuspend { write(getApplication()) } }
    }
}
