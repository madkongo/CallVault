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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.baba.callvault.R
import com.baba.callvault.data.recordings.DeviceFolderRescan
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.system.PersistentFolderPickerContract
import com.baba.callvault.ui.common.RecordingLabel
import com.baba.callvault.ui.viewmodels.HomeViewModel

/** What is left after a delete that did not finish, and how to finish it (moved out of HomeScreen, C182). */
@Composable
internal fun DeleteOutcomeDialog(viewModel: HomeViewModel) {
    val deleteOutcome by viewModel.deleteOutcome.collectAsStateWithLifecycle()
    // BabApps #557: "Choose folder" for a device copy whose own folder cannot be read; the picker opens at that folder when it can.
    val deleteFolderPicker = rememberLauncherForActivityResult(PersistentFolderPickerContract()) { picked ->
        if (picked != null) viewModel.regrantDeleteFolder(picked) // cancelled: the dialog stays as it was
    }
    val recordings = viewModel.uiState.collectAsStateWithLifecycle().value.recordings
    deleteOutcome?.let { outcome ->
        // A copy the provider refused to delete: the recording and its notes are kept, and Retry tries that copy again.
        val unreadable = outcome.survivors.filter { it.folderUnreadable }
        val retryable = outcome.survivors.any { !it.folderUnreadable }
        AlertDialog(
            onDismissRequest = viewModel::dismissDeleteOutcome,
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // A copy the provider REFUSED, one it could not be asked about, and one whose folder cannot be read are different
                    // states, with different words.
                    fun has(kind: RecordingDeleter.CopyKind, unknown: Boolean) =
                        outcome.survivors.any { it.kind == kind && it.unknown == unknown && !it.folderUnreadable }
                    if (has(RecordingDeleter.CopyKind.DRIVE, false)) Text(stringResource(R.string.delete_drive_copy_failed))
                    if (has(RecordingDeleter.CopyKind.DRIVE, true)) Text(stringResource(R.string.delete_drive_copy_unreachable))
                    if (has(RecordingDeleter.CopyKind.DEVICE, false)) Text(stringResource(R.string.delete_device_copy_failed))
                    if (has(RecordingDeleter.CopyKind.DEVICE, true)) Text(stringResource(R.string.delete_device_copy_unreachable))
                    if (unreadable.isNotEmpty()) Text(stringResource(R.string.delete_device_folder_unreadable))
                    if (outcome.failed) Text(stringResource(R.string.delete_failed_generic))
                    // A call a merge or un-merge was working on was left alone: it says which, and why (BabApps #582).
                    if (outcome.held.isNotEmpty()) {
                        val labels = outcome.held.joinToString { RecordingLabel.forDisplayName(recordings, it) }
                        Text(stringResource(R.string.delete_held_by_merge, labels))
                    }
                }
            },
            // Retry only where a copy is left to retry; a copy whose folder cannot be read gets "Choose folder" instead (Retry would
            // fail the same way until access is given back). A failed clean-up is finished by the app itself at its next start.
            confirmButton = {
                Row {
                    if (unreadable.isNotEmpty()) {
                        val initial = DeviceFolderRescan.treeOf(unreadable.first().uri)
                        TextButton(onClick = { deleteFolderPicker.launch(initial) }) { Text(stringResource(R.string.delete_choose_folder)) }
                    }
                    if (retryable) TextButton(onClick = viewModel::retryDelete) { Text(stringResource(R.string.delete_retry)) }
                    if (outcome.survivors.isEmpty()) TextButton(onClick = viewModel::dismissDeleteOutcome) { Text(stringResource(R.string.general_ok)) }
                }
            },
            dismissButton = if (outcome.survivors.isNotEmpty()) {
                { TextButton(onClick = viewModel::dismissDeleteOutcome) { Text(stringResource(R.string.general_ok)) } }
            } else null,
        )
    }
}
