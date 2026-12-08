/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.data.setAfterCallAskOnOpen
import com.baba.callvault.data.isAfterCallAskOnOpen
import com.baba.callvault.data.isAfterCallBackupWhileWaiting
import com.baba.callvault.data.getAfterCallUnansweredHours
import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.AfterCallMode
import com.baba.callvault.data.AppPreferences.AfterCallUnanswered
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.services.recording.aftercall.AfterCallSettings
import com.baba.callvault.ui.common.M3DropdownField
import com.baba.callvault.ui.common.OptionItem

/** The five "Decide after" choices and their labels. */
@StringRes
internal fun delayLabelRes(hours: Int): Int = when (AfterCallPolicy.delayHoursOf(hours)) {
    1 -> R.string.settings_after_call_delay_1h
    6 -> R.string.settings_after_call_delay_6h
    72 -> R.string.settings_after_call_delay_3d
    168 -> R.string.settings_after_call_delay_7d
    else -> R.string.settings_after_call_delay_24h
}

/** Applies the choice and the period together, off the main thread (it touches WorkManager and the store). */
internal fun applyUnanswered(context: Context, choice: AfterCallUnanswered, hours: Int) {
    val app = context.applicationContext
    Thread { AfterCallSettings.setUnanswered(app, choice, hours) }.apply { isDaemon = true; name = "cv-after-call-unanswered" }.start()
}

/** "Decide after": 1 h / 6 h / 24 h / 3 days / 7 days. Hidden while the choice is Keep asking (it never decides). */
@Composable
internal fun AfterCallDelayRow() {
    val context = LocalContext.current
    val prefs = remember { AppPreferences(context) }
    var hours by remember { mutableStateOf(AfterCallPolicy.delayHoursOf(prefs.getAfterCallUnansweredHours())) }
    var pending by rememberSaveable { mutableStateOf<PendingDeletingChange?>(null) }
    val options = AfterCallPolicy.DELAY_HOURS.map { OptionItem(it.toString(), stringResource(delayLabelRes(it))) }
    val effective = AfterCallPolicy.effectiveChoice(prefs.getAfterCallUnanswered(), hours, prefs.isAfterCallBackupWhileWaiting())
    if (effective.choice == AfterCallUnanswered.WAIT) return
    DropdownRow {
        WithInfo(stringResource(R.string.settings_after_call_delay_label), stringResource(R.string.settings_after_call_delay_desc)) {
            M3DropdownField(
                label = stringResource(R.string.settings_after_call_delay_label),
                selected = options.first { it.key == hours.toString() },
                options = options,
                onOptionSelected = { picked ->
                    val to = AfterCallPolicy.delayHoursOf(picked.key.toInt())
                    val change = DeletingChangeRules.shorterDelay(
                        modeIsAsk = prefs.getAfterCallMode() == AfterCallMode.ASK,
                        unansweredDeletes = prefs.getAfterCallUnanswered() == AfterCallUnanswered.DELETE_AFTER_24H,
                        fromHours = hours, toHours = to,
                    )
                    if (change != null) {
                        pending = change
                    } else {
                        applyUnanswered(context, prefs.getAfterCallUnanswered(), to)
                        hours = to
                    }
                },
            )
        }
    }
    pending?.let { change ->
        DeletingChangeDialog(
            change = change,
            onConfirm = {
                if (DeletingChangeDecisions.mayProceed(change, DeletingChangeRules.Snapshot.read(prefs))) {
                    applyUnanswered(context, prefs.getAfterCallUnanswered(), change.to.toInt())
                    hours = change.to.toInt()
                }
                pending = null
            },
            onDismiss = { pending = null },
        )
    }
}

/** "Back up waiting calls right away" (BabApps #548). Turning it off while Keep asking is chosen asks first and moves it to Keep after 7 days. */
@Composable
internal fun AfterCallBackupRow() {
    val context = LocalContext.current
    val prefs = remember { AppPreferences(context) }
    var on by remember { mutableStateOf(prefs.isAfterCallBackupWhileWaiting()) }
    var confirmOff by rememberSaveable { mutableStateOf(false) }
    val apply: (Boolean) -> Unit = { enabled ->
        on = enabled
        val app = context.applicationContext
        Thread { AfterCallSettings.setBackupWhileWaiting(app, enabled) }.apply { isDaemon = true; name = "cv-after-call-backup" }.start()
    }
    SettingsToggleRow(
        label = stringResource(R.string.settings_after_call_backup_label),
        description = stringResource(if (on) R.string.settings_after_call_backup_desc_on else R.string.settings_after_call_backup_desc_off),
        checked = on,
        onCheckedChange = { enabled ->
            if (!enabled && prefs.getAfterCallUnanswered() == AfterCallUnanswered.WAIT) confirmOff = true else apply(enabled)
        },
    )
    if (confirmOff) {
        AlertDialog(
            onDismissRequest = { confirmOff = false },
            title = { Text(stringResource(R.string.settings_after_call_backup_off_keep_asking_title)) },
            text = { Text(stringResource(R.string.settings_after_call_backup_off_keep_asking_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmOff = false
                    // Keep asking cannot stay with backup off: it becomes Keep after 7 days (H1), then the switch goes off.
                    val app = context.applicationContext
                    on = false
                    Thread {
                        AfterCallSettings.setUnanswered(app, AfterCallUnanswered.KEEP, AfterCallPolicy.MAX_UNANSWERED_HOURS)
                        AfterCallSettings.setBackupWhileWaiting(app, false)
                    }.apply { isDaemon = true; name = "cv-after-call-backup" }.start()
                }) { Text(stringResource(R.string.g09_change_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirmOff = false }) { Text(stringResource(R.string.general_cancel)) } },
        )
    }
}

/** "Also ask when I open CallVault": opt-in (GitHub #94). The list itself is [AfterCallWaitingDialog]. */
@Composable
internal fun AfterCallOnOpenRow() {
    val context = LocalContext.current
    val prefs = remember { AppPreferences(context) }
    var on by remember { mutableStateOf(prefs.isAfterCallAskOnOpen()) }
    SettingsToggleRow(
        label = stringResource(R.string.settings_after_call_on_open_label),
        description = stringResource(R.string.settings_after_call_on_open_desc),
        checked = on,
        onCheckedChange = { prefs.setAfterCallAskOnOpen(it); on = it },
    )
}
