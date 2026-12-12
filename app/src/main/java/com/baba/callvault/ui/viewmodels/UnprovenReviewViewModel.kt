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
import com.baba.callvault.system.storage.UnprovenReview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The storage review's list and ticks (BabApps #157). Nothing is ticked when it opens: a file is adopted only by the user's own ticks.
 * [items] is null while reading and when the catalogue cannot be read.
 */
class UnprovenReviewViewModel(application: Application) : AndroidViewModel(application) {

    private val _items = MutableStateFlow<List<UnprovenReview.Item>?>(null)
    val items: StateFlow<List<UnprovenReview.Item>?> = _items.asStateFlow()

    private val _ticked = MutableStateFlow<Set<String>>(emptySet())
    val ticked: StateFlow<Set<String>> = _ticked.asStateFlow()

    fun load() {
        viewModelScope.launch(Dispatchers.IO) {
            _items.value = UnprovenReview.list(getApplication())
            _ticked.value = emptySet()
        }
    }

    fun toggle(name: String) { _ticked.value = _ticked.value.let { if (name in it) it - name else it + name } }

    fun tickAll() { _ticked.value = _items.value.orEmpty().mapTo(HashSet()) { it.displayName } }

    fun tickNone() { _ticked.value = emptySet() }

    /** Confirms the ticked names; [onDone] runs after the write (also when it failed, so the list is read again). */
    fun confirm(onDone: () -> Unit) {
        val names = _ticked.value
        viewModelScope.launch(Dispatchers.IO) {
            if (names.isNotEmpty()) UnprovenReview.confirm(getApplication(), names)
            _items.value = UnprovenReview.list(getApplication())
            _ticked.value = emptySet()
            onDone()
        }
    }
}
