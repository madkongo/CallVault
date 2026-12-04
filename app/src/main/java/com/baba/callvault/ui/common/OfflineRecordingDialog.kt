/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.integrations.adb.LoopbackArm
import com.baba.callvault.ui.viewmodels.OfflineToggleRunner
import com.baba.callvault.integrations.adb.ShizukuServerKind
import kotlinx.coroutines.delay

/** Whether the dialog is turning off-Wi-Fi recording ON (with a warning gate) or OFF. */
enum class OfflineDialogMode { ENABLE, DISABLE }

private const val SUCCESS_AUTO_CLOSE_MS = 3_000L

/**
 * Walks the user through enabling/disabling off-Wi-Fi (loopback) recording WITH live feedback, so the
 * ADB work (arming/disarming — a few seconds, incl. a brief Wireless-Debugging blip) is never a silent
 * wait. The dialog itself is the feedback — there is no toast.
 *
 * What it shows comes from [OfflineToggleRunner] (G11-A, N2-084), which holds the transition for the process: a rotation
 * mid-arm keeps the spinner, and the result (with the failure's reason) is shown when the screen comes back, until OK.
 *  - Warning: the security warning, Continue / Cancel. The only local step (the caller keeps it saveable).
 *  - Working: a live spinner, no buttons, can't be dismissed mid-arm.
 *  - Succeeded: "it's on", OK, and it **auto-closes after 3 s**.
 *  - Failed: the reason (see [LoopbackArm]), OK.
 *  - LeftOpen: a call is being recorded, so the listener stays open until the phone restarts.
 */
@Composable
fun OfflineRecordingDialog(
    view: OfflineToggleRunner.DialogView,
    onContinue: () -> Unit,
    onClose: () -> Unit,
) {
    // Read once, when the dialog opens: it decides a sentence in the warning, and a Shizuku that starts or
    // stops while the user reads it would make the text change under them for no benefit.
    // Off the main thread (BabApps #505); false until the bounded read answers, and false when the server does not.
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    // Null when no server runs; otherwise who it runs as, from its uid. One read, so the sentence cannot change under the reader.
    val shizukuKind by androidx.compose.runtime.produceState<ShizukuServerKind?>(null) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (com.baba.callvault.server.ShizukuStatusRead.isRunning(appContext)) {
                ShizukuServerKind.ofUid(com.baba.callvault.server.ShizukuBackend.probe().uid)
            } else {
                null
            }
        }
    }

    // Auto-close a short moment after a successful enable; the OK button can close it sooner.
    if (view is OfflineToggleRunner.DialogView.Succeeded) {
        LaunchedEffect(view.seq) {
            delay(SUCCESS_AUTO_CLOSE_MS)
            onClose()
        }
    }

    val titleContent: (@Composable () -> Unit)? =
        if (view == OfflineToggleRunner.DialogView.Warning) {
            { Text(stringResource(R.string.offline_recording_warning_title)) }
        } else {
            null
        }

    // While Working the dialog is not dismissable — the arm/disarm must not be interrupted.
    val dismissable = view !is OfflineToggleRunner.DialogView.Working

    AlertDialog(
        onDismissRequest = { if (dismissable) onClose() },
        title = titleContent,
        text = {
            when (view) {
                // Two paragraphs when Shizuku is running, one when it is not. Arming restarts adbd, which
                // stops a Shizuku server that is nothing to do with CallVault — and this dialog is the one
                // moment the user can still say no, so the cost belongs here rather than in a notification
                // after the fact. See ShizukuChurnPolicy.
                OfflineToggleRunner.DialogView.Warning -> Text(
                    stringResource(R.string.offline_recording_warning_message) +
                        shizukuKind?.let { "\n\n" + stringResource(offlineShizukuWarningRes(it)) }.orEmpty()
                )
                is OfflineToggleRunner.DialogView.Working -> WorkingRow(
                    if (view.mode == OfflineDialogMode.ENABLE) R.string.home_whatsnew_offline_enabling
                    else R.string.offline_recording_disabling,
                )
                is OfflineToggleRunner.DialogView.Succeeded -> Text(stringResource(R.string.offline_recording_on))
                // The reason, not a guess: see LoopbackArm. Shown after a rotation too (N2-084).
                is OfflineToggleRunner.DialogView.Failed -> Text(stringResource(view.reason.messageRes()))
                is OfflineToggleRunner.DialogView.LeftOpen -> Text(stringResource(R.string.offline_left_open_recording))
                is OfflineToggleRunner.DialogView.Unknown -> Text(stringResource(R.string.offline_toggle_result_unknown))
            }
        },
        confirmButton = {
            when (view) {
                OfflineToggleRunner.DialogView.Warning ->
                    TextButton(onClick = onContinue) { Text(stringResource(R.string.offline_recording_warning_continue)) }
                is OfflineToggleRunner.DialogView.Working -> Unit // no button while the work is in flight
                else -> TextButton(onClick = onClose) { Text(stringResource(R.string.general_ok)) }
            }
        },
        dismissButton = {
            if (view == OfflineToggleRunner.DialogView.Warning) {
                TextButton(onClick = onClose) { Text(stringResource(R.string.general_cancel)) }
            }
        },
    )
}

/** The sentence about Shizuku in the warning: a shell server stops, a root one does not, an unknown one is not claimed either way (BabApps #519). */
@StringRes
internal fun offlineShizukuWarningRes(kind: ShizukuServerKind): Int = when (kind) {
    ShizukuServerKind.SHELL -> R.string.offline_recording_warning_shizuku
    ShizukuServerKind.ROOT -> R.string.offline_recording_warning_shizuku_root
    ShizukuServerKind.UNKNOWN -> R.string.offline_recording_warning_shizuku_unknown
}

@Composable
private fun WorkingRow(@StringRes textRes: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(12.dp))
        Text(stringResource(textRes))
    }
}

/** What to tell the user about a failed arming attempt. */
@StringRes
private fun LoopbackArm.messageRes(): Int = when (this) {
    // Never shown — ARMED is the success path — but a `when` that cannot be exhaustive is worse.
    LoopbackArm.ARMED -> R.string.offline_recording_on
    LoopbackArm.NEEDS_WIRELESS_DEBUGGING -> R.string.offline_failed_needs_wd
    LoopbackArm.NO_ADB_SERVICE -> R.string.offline_failed_no_service
    LoopbackArm.NO_WIFI -> R.string.offline_failed_no_wifi
    LoopbackArm.NEEDS_USB_DEBUGGING -> R.string.offline_failed_needs_usb
    LoopbackArm.WIRELESS_DEBUGGING_REFUSED -> R.string.offline_failed_wd_refused
    LoopbackArm.PORT_DID_NOT_COME_UP -> R.string.offline_failed_port
    LoopbackArm.BUSY_RECORDING -> R.string.offline_failed_recording
    LoopbackArm.BUSY_CALL -> R.string.offline_failed_call
}
