/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.PreferencesTrashSettings
import com.baba.callvault.ui.screens.TrashUi
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.data.recordings.DeleteScope
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingSource

/**
 * Confirmation shown before permanently deleting a recording, one copy of it, or its transcript.
 *
 * @param message The pre-resolved confirmation message. Defaults to the delete-all-copies wording;
 *                callers deleting a single Device/Drive copy pass a copy-specific message instead.
 * @param body    Optional extra content below the message — used by [DeleteCopiesDialog] for the
 *                scope question, so that a dialog asking one more thing is still this same dialog.
 */
@Composable
fun DeleteRecordingDialog(
    name: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    message: String = stringResource(R.string.home_delete_confirm_message, name),
    title: String = stringResource(R.string.home_delete_confirm_title),
    body: (@Composable () -> Unit)? = null,
    confirmEnabled: Boolean = true,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(imageVector = Icons.Filled.Delete, contentDescription = null) },
        title = { Text(text = title) },
        text = {
            Column {
                Text(text = message)
                body?.invoke()
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmEnabled) {
                Text(text = stringResource(R.string.home_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.general_cancel))
            }
        }
    )
}

/**
 * Deleting one recording — asking which copies when it is kept in two places.
 *
 * A row is not a file. A recording saved both on the device and in a Drive folder is shown as one
 * card carrying two URIs, so "delete this" is ambiguous, and guessing destroys a copy the user meant
 * to keep. The question is asked *only* when it is genuinely ambiguous: a recording that exists in
 * one place gets the plain confirmation, because a three-way choice with one real answer is a
 * puzzle rather than a safeguard.
 *
 * The choice is one dropdown rather than three buttons — the same shape the bulk delete uses, and
 * for the same reason recorded there: three destructive actions laid out side by side turn a single
 * decision into a wall of them, and put the dangerous option next to the safe one.
 *
 * **Pinned to its copies (G11-A, N2-026, H2).** The dialog remembers the copy URIs and sizes it opened with, saved across
 * recreation with the choice. If the row's copies change while it is open (a copy vanished, an upload added one, a size
 * changed) it asks again with nothing pre-selected, so a choice made for two copies is never applied to the one left. The
 * plain one-copy dialog names the copy it deletes.
 *
 * @param onConfirm receives what to delete; [DeleteAction.Nothing] is never passed.
 */
@Composable
fun DeleteCopiesDialog(
    item: RecordingItem,
    name: String,
    onConfirm: (DeleteAction) -> Unit,
    onDismiss: () -> Unit,
    /**
     * Where the pin starts: null opens it on [item] now. The trash dialog (#539) passes the pin it opened with, settled against the
     * live row, so a copy set that changed while the user was choosing asks again with nothing selected (G11-A H2).
     */
    initial: DeleteDialogState? = null,
) {
    var saved by rememberSaveable(item.displayName, stateSaver = DeleteDialogStateSaver) {
        mutableStateOf(initial ?: DeleteDialogState.opened(item))
    }
    val state = DeleteDialogState.settle(saved, item)
    if (state != saved) SideEffect { saved = state }
    val pin = state.pin ?: return
    val confirm = { DeleteAction.of(state, item).takeIf { it != DeleteAction.Nothing }?.let(onConfirm) ?: Unit }

    if (!pin.isBoth) {
        DeleteRecordingDialog(
            name = name,
            title = stringResource(if (pin.device != null) R.string.delete_only_copy_device_title else R.string.delete_only_copy_drive_title),
            onConfirm = { confirm() },
            onDismiss = onDismiss,
            body = if (state.reasked) { { ChangedLine() } } else null,
        )
        return
    }

    val options = listOf(
        DeleteScope.BOTH to R.string.home_bulk_delete_both,
        DeleteScope.DEVICE to R.string.home_bulk_delete_device_only,
        DeleteScope.DRIVE to R.string.home_bulk_delete_drive_only
    ).map { (option, labelRes) ->
        val label = stringResource(labelRes)
        val bytes = item.bytesFor(option)
        OptionItem(
            key = option.name,
            // The size rides along so the consequence is visible while choosing. Omitted rather than
            // shown as "0 B" when a copy's size is unknown — a wrong number here reads as authority.
            label = if (bytes == null) label
            else stringResource(R.string.home_delete_scope_option_size, label, formatByteSize(bytes))
        )
    }

    // What survives, named. A copy the user believed they had deleted — or one they destroyed
    // without meaning to — is the outcome that must never be discovered later from the list.
    val kept = when (state.scope) {
        DeleteScope.DEVICE -> stringResource(R.string.home_bulk_delete_kept_drive, name)
        DeleteScope.DRIVE -> stringResource(R.string.home_bulk_delete_kept_device, name)
        DeleteScope.BOTH, null -> null
    }

    DeleteRecordingDialog(
        name = name,
        title = stringResource(R.string.home_delete_confirm_title),
        message = stringResource(R.string.home_delete_scope_message),
        onConfirm = { confirm() },
        onDismiss = onDismiss,
        // Nothing is chosen after a re-ask: Delete waits for the user's new choice.
        confirmEnabled = state.scope != null,
        body = {
            if (state.reasked) ChangedLine()
            // No spacer before it: M3DropdownField carries its own vertical padding, and the two
            // together leave an empty band that makes the dialog taller than its content.
            M3DropdownField(
                label = stringResource(R.string.home_bulk_delete_scope_label),
                selected = options.firstOrNull { it.key == state.scope?.name } ?: OptionItem(key = "", label = ""),
                options = options,
                onOptionSelected = { saved = state.copy(scope = DeleteScope.valueOf(it.key)) }
            )
            if (kept != null) {
                Text(
                    text = kept,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    )
}

/** "The copies of this recording changed while this was open. Choose again." */
@Composable
private fun ChangedLine() {
    Text(
        text = stringResource(R.string.delete_copies_changed),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
    )
}

/**
 * How many bytes [scope] would free for this recording, or null when that cannot be known.
 *
 * The per-copy sizes are only populated for a recording found in both places, which is the only
 * case this is ever asked about.
 */
private fun RecordingItem.bytesFor(scope: DeleteScope): Long? = when (scope) {
    DeleteScope.DEVICE -> localSizeBytes
    DeleteScope.DRIVE -> driveSizeBytes
    DeleteScope.BOTH -> {
        val local = localSizeBytes
        val drive = driveSizeBytes
        if (local != null && drive != null) local + drive else null
    }
}

/**
 * A delete with the trash in front of it (#539 part C, design §1.3 step 1). Picks the dialog once, when it opens, by
 * [TrashUi.dialogMode] (the router's mustAsk / choiceFor):
 *  - ASK: [DeleteChoiceDialog] (layout B). "Remember my choice" saves the answer as "When I delete" before the act.
 *  - CONFIRM_TRASH ("Always move to trash"): [MoveToTrashConfirmDialog].
 *  - PERMANENT (the trash off, or "Always delete permanently"): [permanentDialog], today's dialog, unchanged.
 * After "Delete permanently" in layout B, [onPermanent] acts at once when nothing more needs asking and returns true; it returns
 * false when today's dialog still has a question (which copies of a two-copy call, a changed pin), and that dialog follows.
 *
 * @param onTrash the caller's trash act (it also closes its own dialog state).
 */
@Composable
fun TrashAwareDelete(
    title: String,
    message: String,
    count: Int,
    onTrash: () -> Unit,
    onPermanent: () -> Boolean,
    /** Today's dialog. It calls `onConfirmed` when its own confirm is pressed, before acting (so "Remember my choice" is kept). */
    permanentDialog: @Composable (onDismiss: () -> Unit, onConfirmed: () -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val settings = remember { PreferencesTrashSettings(context) }
    // Decided when the dialog opens and kept across rotation, so the layout never changes under the user's finger.
    val mode = rememberSaveable { TrashUi.dialogMode(settings) }
    val keepDays = remember { settings.keepDays() }
    var permanentStep by rememberSaveable { mutableStateOf(false) }
    // "Remember my choice" ticked for a "Delete permanently" that still has a step to go: saved only if that step is confirmed.
    var pendingRemember by rememberSaveable { mutableStateOf(false) }
    val save = { choice: DeleteChoice, rememberIt: Boolean, acted: Boolean ->
        TrashUi.rememberToSave(choice, rememberIt, acted)?.let(settings::setDeleteDefault)
        Unit
    }
    if (permanentStep || mode == TrashUi.DialogMode.PERMANENT) {
        permanentDialog(onDismiss) { save(DeleteChoice.PERMANENT, pendingRemember, true) }
        return
    }
    when (mode) {
        TrashUi.DialogMode.CONFIRM_TRASH -> MoveToTrashConfirmDialog(
            title = stringResource(R.string.trash_confirm_title),
            message = message,
            keepDays = keepDays,
            onConfirm = onTrash,
            onDismiss = onDismiss,
            count = count,
        )
        else -> DeleteChoiceDialog(
            title = title,
            message = message,
            count = count,
            keepDays = keepDays,
            onConfirm = { choice, rememberIt ->
                when (choice) {
                    DeleteChoice.TRASH -> {
                        save(choice, rememberIt, true)
                        onTrash()
                    }
                    DeleteChoice.PERMANENT -> if (onPermanent()) {
                        save(choice, rememberIt, true)
                    } else {
                        // Today's dialog still has a question (which copies, a changed copy set, the only-record warning).
                        pendingRemember = rememberIt
                        permanentStep = true
                    }
                }
            },
            onDismiss = onDismiss,
        )
    }
}

/**
 * The single-recording delete (U1 row ⋮, U2 playback screen) with the trash in front of it. "Move to trash" trashes the whole call
 * by name ([onTrash]). "Delete permanently" is today's path exactly: a one-copy call acts on its pinned copy at once (the pin taken
 * when the dialog opened, checked against the live row: a changed pin falls through to [DeleteCopiesDialog], which asks again);
 * a two-copy call goes on to [DeleteCopiesDialog] for which copies (U4 single-copy deletes stay permanent).
 *
 * @param onPermanent receives what to delete permanently; [DeleteAction.Nothing] is never passed.
 */
@Composable
fun TrashAwareDeleteCopies(
    item: RecordingItem,
    name: String,
    onTrash: () -> Unit,
    onPermanent: (DeleteAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val opened = rememberSaveable(item.displayName, saver = DeleteDialogStateSaver) { DeleteDialogState.opened(item) }
    TrashAwareDelete(
        title = stringResource(R.string.home_delete_confirm_title),
        message = name,
        count = 1,
        onTrash = onTrash,
        onPermanent = {
            val action = DeleteAction.of(opened, item)
            if (opened.pin?.isBoth == false && action is DeleteAction.PinnedCopy) {
                onPermanent(action)
                true
            } else {
                false
            }
        },
        permanentDialog = { dismiss, confirmed ->
            DeleteCopiesDialog(
                item = item,
                name = name,
                onConfirm = { action ->
                    confirmed()
                    onPermanent(action)
                },
                onDismiss = dismiss,
                // The pin taken when the trash dialog opened, settled against the live row: a changed copy set re-asks with nothing
                // selected and the "copies changed" line (G11-A H2), instead of a fresh "Both copies" pre-selected.
                initial = DeleteDialogState.settle(opened, item),
            )
        },
        onDismiss = onDismiss,
    )
}
