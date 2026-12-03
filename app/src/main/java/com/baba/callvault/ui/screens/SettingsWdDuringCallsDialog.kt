/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.integrations.adb.UsbTurnOffOffer

/**
 * The question before "Wireless debugging only during calls" is chosen (BabApps #124, design W1-G04 §7.5): what the mode costs, said
 * before the user picks it. Holds no state; the row keeps "asked" in rememberSaveable.
 */
@Composable
internal fun WdDuringCallsChoiceDialog(
    offlineRecordingOn: Boolean,
    usbDebuggingOn: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    /** BabApps #497: what the dialog says and offers about USB debugging (decided off the main thread by the row). */
    usbOffer: UsbTurnOffOffer = UsbTurnOffOffer.NONE,
    onConfirmAndTurnOffUsb: () -> Unit = {},
    /** BabApps #496: the consent that needs no listener is offered first ("Stay paired for good"); its question opens from Home. */
    offerStayPaired: Boolean = false,
    onConfirmAndAskStayPaired: () -> Unit = {},
) {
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
                if (usbOffer == UsbTurnOffOffer.EXPLAIN_NOT_OURS) add(stringResource(R.string.g04e2_usb_off_not_ours))
                if (offerStayPaired) add(stringResource(R.string.g04e2_stay_paired_offer))
            }
            Column {
                Text(parts.joinToString("\n\n"))
                if (offerStayPaired) TextButton(onClick = onConfirmAndAskStayPaired) { Text(stringResource(R.string.g04e2_stay_paired_button)) }
                when (usbOffer) {
                    UsbTurnOffOffer.OFFER -> TextButton(onClick = onConfirmAndTurnOffUsb) { Text(stringResource(R.string.g04e2_usb_off_button)) }
                    UsbTurnOffOffer.WAIT_FOR_OFFLINE_OFF -> Text(stringResource(R.string.g04e2_usb_off_wait))
                    UsbTurnOffOffer.NONE, UsbTurnOffOffer.EXPLAIN_NOT_OURS -> Unit
                }
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.g04e_wd_during_calls_dialog_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_cancel)) } },
    )
}
