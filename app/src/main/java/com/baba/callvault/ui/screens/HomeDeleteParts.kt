/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.recordings.DeleteScope
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.RecordingSelection
import com.baba.callvault.ui.common.DeleteAction
import com.baba.callvault.ui.common.DeleteScopeStateSaver
import com.baba.callvault.ui.common.M3DropdownField
import com.baba.callvault.ui.common.OptionItem
import com.baba.callvault.ui.common.RecordingLabel

// The library's delete pieces that need none of HomeScreen's state, moved out of HomeScreen.kt (FILE_SIZE, C182): the bulk
// delete's which-copies dialog and the shared single-delete dispatch.

/**
 * Confirms a bulk delete, and asks which copies when the answer is not obvious.
 *
 * The scope question only appears when the selection actually holds a recording kept both on the
 * device and in Drive. Asking every time would put a three-way choice in front of an unambiguous
 * delete; never asking would guess, and guessing here destroys files.
 */
@Composable
internal fun BulkDeleteDialog(
    items: List<RecordingItem>,
    needsScopeChoice: Boolean,
    onConfirm: (DeleteScope) -> Unit,
    onDismiss: () -> Unit,
) {
    // Which copies to remove is ONE choice, so it is one field. Laying the three out as buttons —
    // whether beside Cancel or stacked down the dialog — turned a single decision into a wall of
    // actions, and put a destructive option next to the safe one.
    //
    // Defaults to both copies, matching what deleting a single row has always done for a recording
    // held in two places. Nothing is destroyed until Delete is pressed either way.
    var scope by rememberSaveable(stateSaver = DeleteScopeStateSaver) {
        mutableStateOf(DeleteScope.BOTH)
    }

    // Each option carries what it would actually do — "Device only (2 of 3)" — so the consequence
    // is visible while choosing rather than discovered afterwards from a recording that survived.
    val options = listOf(
        DeleteScope.BOTH to R.string.home_bulk_delete_both,
        DeleteScope.DEVICE to R.string.home_bulk_delete_device_only,
        DeleteScope.DRIVE to R.string.home_bulk_delete_drive_only,
    ).map { (s, labelRes) ->
        OptionItem(
            key = s.name,
            label = stringResource(
                R.string.home_bulk_delete_option_count,
                stringResource(labelRes),
                RecordingSelection.affectedCount(items, s),
                items.size,
            ),
        )
    }

    // Which recordings the chosen scope leaves alone, named where there are few enough to name.
    val skipped = RecordingSelection.skipped(items, scope)
    val keptSubject = when {
        skipped.isEmpty() -> null
        skipped.size <= MAX_NAMED_SKIPPED ->
            skipped.joinToString(", ") { RecordingLabel.of(it) ?: it.displayName }
        else -> pluralStringResource(R.plurals.home_bulk_delete_kept_count, skipped.size, skipped.size)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pluralStringResource(R.plurals.home_bulk_delete_title, items.size, items.size)) },
        text = {
            Column {
                Text(
                    stringResource(
                        if (needsScopeChoice) R.string.home_bulk_delete_scope_message
                        else R.string.home_bulk_delete_message
                    )
                )
                if (needsScopeChoice) {
                    // No spacer: M3DropdownField carries its own vertical padding, and the two
                    // together left an empty band that made the card taller than its content.
                    M3DropdownField(
                        label = stringResource(R.string.home_bulk_delete_scope_label),
                        selected = options.first { it.key == scope.name },
                        options = options,
                        onOptionSelected = { scope = DeleteScope.valueOf(it.key) },
                    )
                    // Names what survives. A recording the user selected for deletion and did not
                    // get is the one outcome they must never have to discover for themselves.
                    if (keptSubject != null) {
                        Text(
                            text = stringResource(
                                if (scope == DeleteScope.DEVICE) R.string.home_bulk_delete_kept_drive
                                else R.string.home_bulk_delete_kept_device,
                                keptSubject,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            }
        },
        // Both buttons live in the confirm slot as one centred row. AlertDialog otherwise packs its
        // two slots into the bottom-right corner, which left the actions hanging off one edge of a
        // wide card.
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
            ) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_cancel)) }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { onConfirm(scope) }) {
                    Text(stringResource(R.string.home_delete))
                }
            }
        },
    )
}

/** Above this many skipped recordings the dialog says "3 recordings" instead of listing them. */
private const val MAX_NAMED_SKIPPED = 2

/**
 * Applies a confirmed single delete (G11-A, N2-026) to one recording.
 *
 * Shared by the row's overflow menu and the playback screen so the two cannot drift into deleting
 * different files from the same answer to the same question. A one-copy row never takes the
 * delete-every-same-named-copy path (a stale catalogue could hide a second copy the row never showed),
 * and never deletes a bare URI either (a stale URI reads "missing" and would cascade the data away
 * while the audio survives): like one side of a BOTH row, it is resolved against its pin first, and
 * nothing is deleted when it cannot be found. A BOTH row with "both" keeps the long-standing name walk.
 */
internal fun deletePinned(
    action: DeleteAction,
    onDeleteAll: () -> Unit,
    onDeletePinned: (DeleteAction.PinnedCopy) -> Unit,
) {
    when (action) {
        DeleteAction.WholeRecording -> onDeleteAll()
        is DeleteAction.PinnedCopy -> onDeletePinned(action)
        DeleteAction.Nothing -> Unit
    }
}
