/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.storage.UnprovenReview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The storage review's list, ticks and steps (BabApps #157). Nothing is ticked when it opens: a file is adopted only by the user's own ticks,
 * and only after a second step that says what the next clean-up will do. [items] is null while reading and when the catalogue cannot be read.
 */
class UnprovenReviewViewModel(application: Application) : AndroidViewModel(application) {

    /** Where the dialog is: the list, the "are you sure" step, the write, and its result (a count, or a failure that changed nothing). */
    sealed interface Stage {
        data object Listing : Stage
        data class Confirming(val preview: UnprovenReview.Preview?, val capSet: Boolean) : Stage
        data object Working : Stage
        data class Done(val marked: Int, val ticked: Int) : Stage
        data object Failed : Stage
    }

    private val _items = MutableStateFlow<List<UnprovenReview.Item>?>(null)
    val items: StateFlow<List<UnprovenReview.Item>?> = _items.asStateFlow()

    private val _ticked = MutableStateFlow<Set<String>>(emptySet())
    val ticked: StateFlow<Set<String>> = _ticked.asStateFlow()

    private val _stage = MutableStateFlow<Stage>(Stage.Listing)
    val stage: StateFlow<Stage> = _stage.asStateFlow()

    /** The write, replaceable in a test. */
    internal var confirmFn: suspend (Context, Collection<UnprovenReview.Item>) -> Int? = { c, i -> UnprovenReview.confirm(c, i) }

    /** The second step's numbers, replaceable in a test. */
    internal var previewFn: suspend (Context, Collection<UnprovenReview.Item>) -> UnprovenReview.Preview? = { c, i -> UnprovenReview.preview(c, i) }

    /** Opens the list afresh: no tick from an earlier opening survives. */
    fun load() {
        _ticked.value = emptySet()
        _stage.value = Stage.Listing
        viewModelScope.launch(Dispatchers.IO) { _items.value = UnprovenReview.list(getApplication()) }
    }

    fun toggle(name: String) { _ticked.value = _ticked.value.let { if (name in it) it - name else it + name } }

    fun tickAll() { _ticked.value = _items.value.orEmpty().mapTo(HashSet()) { it.displayName } }

    fun tickNone() { _ticked.value = emptySet() }

    /** The files the user saw when step two opened: a retry after a failed write is bound to these, not to a list read again meanwhile. */
    private var pending: List<UnprovenReview.Item> = emptyList()

    private fun tickedItems() = _items.value.orEmpty().filter { it.displayName in _ticked.value }

    /** Step two: nothing is written. Shows how many of the ticked files the next clean-up deletes, and whether the space limit then counts them. */
    fun requestConfirm() {
        val chosen = tickedItems()
        if (chosen.isEmpty()) return
        pending = chosen
        viewModelScope.launch(Dispatchers.IO) {
            val prefs = AppPreferences(getApplication())
            val preview = previewFn(getApplication(), chosen)
            _stage.value = Stage.Confirming(preview, capSet = prefs.getStorageCapBytes() > 0L)
        }
    }

    /** Back from step two to the list, ticks kept. */
    fun back() { if (_stage.value is Stage.Confirming || _stage.value == Stage.Failed) _stage.value = Stage.Listing }

    /** Cancel or close: the ticks and the step are forgotten. */
    fun cancel() {
        _ticked.value = emptySet()
        _stage.value = Stage.Listing
    }

    /** Step three, only from step two: writes the ticked files and reports the result. A failed write keeps the ticks and the list the user saw. */
    fun confirm() {
        val step = _stage.value as? Stage.Confirming ?: return
        if (step.preview == null) return // a step that could not say what happens next cannot be confirmed
        val chosen = pending
        _stage.value = Stage.Working
        viewModelScope.launch(Dispatchers.IO) {
            val marked = confirmFn(getApplication(), chosen)
            if (marked != null) {
                _items.value = UnprovenReview.list(getApplication())
                _ticked.value = emptySet()
            }
            _stage.value = if (marked == null) Stage.Failed else Stage.Done(marked, chosen.size)
        }
    }
}
