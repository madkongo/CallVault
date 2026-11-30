/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.ui.screens

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R

/**
 * "Turn all off" in the per-app list (G03-C, H6): names, one per line, every app the switch will turn off, and says neutrally which
 * protected apps stay on and why. Nothing is ever switched off silently. With nothing to switch off the button is disabled and the
 * dialog only explains what stays on. Its state is held by [VoipAppPicker] (a group is chosen, then this is shown).
 */
@Composable
internal fun VoipTurnOffDialog(
    targets: List<CallingApp>,
    staysOn: List<CallingApp>,
    onConfirm: (List<CallingApp>) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.g03c_turn_all_off_title)) },
        text = {
            Text(
                buildString {
                    append(targets.joinToString("\n") { it.label })
                    if (staysOn.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append(stringResource(R.string.g03c_turn_all_off_protected, staysOn.joinToString(", ") { it.label }))
                    }
                },
            )
        },
        confirmButton = {
            TextButton(enabled = targets.isNotEmpty(), onClick = { onConfirm(targets) }) { Text(stringResource(R.string.g03c_turn_all_off_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}
