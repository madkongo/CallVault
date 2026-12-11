/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.ui.screens.TrashUi
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.ui.theme.LocalCvBrand

/** Test tags of the delete dialog's two choices and its checkbox. */
const val DELETE_CHOICE_TRASH_TAG = "delete_choice_trash"
const val DELETE_CHOICE_PERMANENT_TAG = "delete_choice_permanent"
const val DELETE_CHOICE_REMEMBER_TAG = "delete_choice_remember"

/**
 * The delete dialog, layout B (owner pick 2026-12-09, #539 part C): a choice (Move to trash, selected by default / Delete
 * permanently) + ONE confirm button that names the choice + "Remember my choice". The trash choice's line names the keep time.
 * Shown only when [com.baba.callvault.data.trash.TrashDeleteRouter.mustAsk] is true; with "Always trash" the caller shows
 * [MoveToTrashConfirmDialog], with "Always delete" or the trash Off today's [DeleteRecordingDialog].
 *
 * Colours are stated, never left to M3 (whose error and secondary roles render coral in this theme): the trash choice and its
 * button are the brand teal, the permanent choice and its button the brand's stated red ([com.baba.callvault.ui.theme.CvBrandColors.recording]).
 *
 * @param count how many recordings (or texts) the delete covers; the caller's [title] names it.
 * @param keepDays the current keep setting, for the trash line.
 * @param onConfirm the chosen [DeleteChoice] and whether "Remember my choice" was ticked (the caller then saves it as the
 *   "When I delete" setting through TrashSettings.setDeleteDefault).
 */
@Composable
fun DeleteChoiceDialog(
    title: String,
    message: String,
    count: Int,
    keepDays: Int,
    onConfirm: (choice: DeleteChoice, remember: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var choice by rememberSaveable { mutableStateOf(DeleteChoice.TRASH) }
    var remember by rememberSaveable { mutableStateOf(false) }
    val teal = LocalCvBrand.current.accent
    val red = LocalCvBrand.current.recording
    AlertDialog(
        onDismissRequest = onDismiss,
        // Tinted on purpose: the M3 default for a dialog icon is the secondary role, which renders coral here and reads as danger.
        icon = { Icon(imageVector = Icons.Filled.Delete, contentDescription = null, tint = teal) },
        title = { Text(text = title) },
        text = {
            // Scrolls at a large font scale instead of pushing the buttons off the screen.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (message.isNotBlank()) Text(text = message, modifier = Modifier.padding(bottom = 8.dp))
                Column(Modifier.selectableGroup()) {
                    ChoiceRow(
                        selected = choice == DeleteChoice.TRASH,
                        label = stringResource(R.string.trash_choice_move),
                        detail = pluralStringResource(TrashUi.keepLine(count, confirm = false), keepDays, keepDays),
                        accent = teal,
                        labelColor = MaterialTheme.colorScheme.onSurface,
                        tag = DELETE_CHOICE_TRASH_TAG,
                        onSelect = { choice = DeleteChoice.TRASH },
                    )
                    ChoiceRow(
                        selected = choice == DeleteChoice.PERMANENT,
                        label = stringResource(R.string.trash_choice_permanent),
                        detail = stringResource(R.string.trash_choice_permanent_desc),
                        accent = red,
                        labelColor = red,
                        tag = DELETE_CHOICE_PERMANENT_TAG,
                        onSelect = { choice = DeleteChoice.PERMANENT },
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(value = remember, role = Role.Checkbox, onValueChange = { remember = it })
                        .testTag(DELETE_CHOICE_REMEMBER_TAG)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = remember, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = teal))
                    Spacer(Modifier.width(8.dp))
                    Text(text = stringResource(R.string.trash_choice_remember), style = MaterialTheme.typography.bodyMedium)
                }
                if (remember) {
                    Text(
                        text = stringResource(R.string.trash_choice_footnote),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            val isTrash = choice == DeleteChoice.TRASH
            TextButton(
                onClick = { onConfirm(choice, remember) },
                colors = ButtonDefaults.textButtonColors(contentColor = if (isTrash) teal else red),
            ) {
                Text(text = stringResource(if (isTrash) R.string.trash_choice_move else R.string.trash_choice_permanent))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(text = stringResource(R.string.general_cancel)) }
        },
    )
}

/**
 * "Always move to trash" (#539): the plain confirm. [message] names what goes (the call's label, or empty for a selection whose
 * [title] names the count); the line under it names the keep time, "it" or "them" by [count]. The button is the brand teal.
 */
@Composable
fun MoveToTrashConfirmDialog(
    title: String,
    message: String,
    keepDays: Int,
    count: Int = 1,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val teal = LocalCvBrand.current.accent
    AlertDialog(
        onDismissRequest = onDismiss,
        // Tinted on purpose: the M3 default for a dialog icon is the secondary role, which renders coral here and reads as danger.
        icon = { Icon(imageVector = Icons.Filled.Delete, contentDescription = null, tint = teal) },
        title = { Text(text = title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (message.isNotBlank()) Text(text = message)
                Text(text = pluralStringResource(TrashUi.keepLine(count, confirm = true), keepDays, keepDays))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, colors = ButtonDefaults.textButtonColors(contentColor = teal)) {
                Text(text = stringResource(R.string.trash_choice_move))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(text = stringResource(R.string.general_cancel)) }
        },
    )
}

/** One radio line: the whole row is the touch target and reads as one radio button to TalkBack. */
@Composable
private fun ChoiceRow(
    selected: Boolean,
    label: String,
    detail: String,
    accent: Color,
    labelColor: Color,
    tag: String,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .testTag(tag)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = accent))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(text = label, style = MaterialTheme.typography.bodyLarge, color = labelColor)
            Text(text = detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
