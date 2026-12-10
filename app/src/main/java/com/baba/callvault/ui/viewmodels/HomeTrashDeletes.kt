/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.net.Uri
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.TrashDeleteRouter
import com.baba.callvault.data.trash.TrashKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * #539 part B, the library screen's trash state, kept out of [HomeViewModel] (FILE_SIZE): the "Moved to trash · Undo" snackbar and
 * the choice each surviving copy was first asked with, so Retry and "Choose folder" repeat it (U6). Used on the main thread only
 * (viewModelScope); the map is replaced whole, never changed in place.
 */
internal class HomeTrashDeletes {
    private val _snack = MutableStateFlow<HomeViewModel.TrashSnack?>(null)
    val snack: StateFlow<HomeViewModel.TrashSnack?> = _snack.asStateFlow()

    private var survivorChoices: Map<String, DeleteChoice> = emptyMap()

    /** The exact entries the latest trash created, by name, for its Undo (replaced by each new trash). */
    private var undoKeys: Map<String, List<TrashKey>> = emptyMap()

    /** The Undo's keys for [names], and how many of [names] have none (not restorable: they stay in the trash). */
    fun undoKeysFor(names: List<String>): Pair<List<TrashKey>, Int> {
        val wanted = names.distinct()
        return wanted.flatMap { undoKeys[it].orEmpty() } to wanted.count { undoKeys[it].isNullOrEmpty() }
    }

    fun clearSnack() {
        _snack.value = null
    }

    /** [uris] split into (to trash, to delete) by their first tap's choice, and forgotten. No record: a delete, as before #539. */
    fun takeRetry(uris: List<Uri>): Pair<List<Uri>, List<Uri>> {
        val split = uris.partition { survivorChoices[it.toString()] == DeleteChoice.TRASH }
        survivorChoices = survivorChoices - uris.map { it.toString() }.toSet()
        return split
    }

    /**
     * One routed delete's result as the screen's [RecordingDeleter.DeleteOutcome]: a delete exactly as before; a trash also shows its
     * snackbar (only when something was trashed). The survivors remember the choice they were asked with.
     */
    fun outcomeOf(routed: TrashDeleteRouter.Routed): RecordingDeleter.DeleteOutcome {
        val (outcome, choice) = when (routed) {
            is TrashDeleteRouter.Routed.Deleted -> routed.outcome to DeleteChoice.PERMANENT
            is TrashDeleteRouter.Routed.Trashed -> {
                val t = routed.outcome
                if (t.trashed.isNotEmpty()) {
                    undoKeys = routed.created.groupBy { it.displayName }
                    _snack.value = HomeViewModel.TrashSnack(t.trashed, t.markedInPlace.size)
                }
                RecordingDeleter.DeleteOutcome(deleted = t.trashed.isNotEmpty(), survivors = t.survivors, failed = t.failed) to DeleteChoice.TRASH
            }
        }
        survivorChoices = survivorChoices + outcome.survivors.associate { it.uri.toString() to choice }
        return outcome
    }
}
