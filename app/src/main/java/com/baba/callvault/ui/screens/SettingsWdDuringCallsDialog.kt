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
 * The question before "Wireless debugging only during calls" is chosen (BabApps #124, design W1-G04 §7.5): what the mode costs, said
 * before the user picks it. Holds no state; the row keeps "asked" in rememberSaveable.
 */
@Composable
internal fun WdDuringCallsChoiceDialog(offlineRecordingOn: Boolean, usbDebuggingOn: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.g04e_wd_during_calls_dialog_title)) },
        text = {
            val parts = buildList {
                add(stringResource(R.string.g04e_wd_mode_during_calls_desc))
                add(stringResource(R.string.g04e_wd_during_calls_apps))
                add(stringResource(R.string.g04e_wd_during_calls_pairing))
                if (offlineRecordingOn) add(stringResource(R.string.g04e_wd_during_calls_offline))
                if (usbDebuggingOn) add(stringResource(R.string.g04e_wd_during_calls_usb))
            }
            Text(parts.joinToString("\n\n"))
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.g04e_wd_during_calls_dialog_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_cancel)) } },
    )
}
