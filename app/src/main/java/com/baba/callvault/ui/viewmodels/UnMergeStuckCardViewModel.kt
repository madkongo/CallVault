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
import com.baba.callvault.R
import com.baba.callvault.data.merge.MergeScratch
import com.baba.callvault.ui.common.RunStop
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class UnMergeStuckCardViewModel(application: Application) : AndroidViewModel(application) {
    internal val copies = MutableStateFlow<List<MergeScratch.Item>>(emptyList())
    internal val unknown = MutableStateFlow(false)
    internal var saving: MergeScratch.Item? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            MergeScratch.changes.collect { load() }
        }
    }

    fun refresh() { viewModelScope.launch(Dispatchers.IO) { load() } }

    private fun load() {
        try {
            copies.value = MergeScratch.list(getApplication())
            unknown.value = false
        } catch (_: Exception) {
            MergeScratch.left(getApplication())
            unknown.value = true
        }
    }

    internal fun save(uri: android.net.Uri?) {
        val item = saving ?: return
        saving = null
        if (uri == null) return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { MergeScratch.export(getApplication(),item,uri) }
            if (!ok) Toast.makeText(getApplication(),R.string.copy_failed,Toast.LENGTH_LONG).show()
            refresh()
        }
    }

    internal fun stop(record: RunStop.Record) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { RunStop.stop(getApplication(),record) }
            val words = when (result) {
                RunStop.Told.STOPPED -> R.string.run_stopped
                RunStop.Told.FAILED -> R.string.run_stop_failed
                RunStop.Told.BUSY -> R.string.run_running
                RunStop.Told.GONE -> R.string.run_gone
            }
            Toast.makeText(getApplication(),words,Toast.LENGTH_LONG).show()
        }
    }
}
