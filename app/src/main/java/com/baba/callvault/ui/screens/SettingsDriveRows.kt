/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.ui.viewmodels.SettingsActions

/**
 * G16-C's rows under "Save and sync" (G16 §4): what goes to Drive. Their visibility and wording rules are plain functions in
 * [DriveRowsRules], so a test pins them without a composition.
 */
internal object DriveRowsRules {

    /** "Also back up other audio" shows while the last backup run met a foreign file, or while it is on (so it can be turned off). */
    fun otherAudioVisible(foreignCount: Int, on: Boolean): Boolean = foreignCount > 0 || on

    enum class OtherAudioSubtitle { BOTH_OFFER, DRIVE_OFFER, DRIVE_NEEDS_CONFIRM }

    /** Which subtitle the row shows: in Drive-only mode an "on" switch without the confirmation asks for it (M9b). */
    fun otherAudioSubtitle(target: StorageTarget, on: Boolean, confirmed: Boolean): OtherAudioSubtitle = when {
        target != StorageTarget.DRIVE -> OtherAudioSubtitle.BOTH_OFFER
        on && !confirmed -> OtherAudioSubtitle.DRIVE_NEEDS_CONFIRM
        else -> OtherAudioSubtitle.DRIVE_OFFER
    }

    /** Turning the switch ON in Drive-only mode opens the confirmation instead of switching at once; everything else is one tap. */
    fun turnOnNeedsConfirmation(target: StorageTarget, want: Boolean): Boolean = want && target == StorageTarget.DRIVE

    /** "Upload again" in Daily/Weekly waits for the next scheduled sweep (round 2, L2): the row says so with a toast. */
    fun uploadAgainWaitsForSchedule(mode: com.baba.callvault.data.SyncScheduleMode): Boolean = mode != com.baba.callvault.data.SyncScheduleMode.IMMEDIATE
}

/** "Also back up other audio in this folder" (G16 §4.2, M9a/M9b), with its Drive-only confirmation. */
@Composable
internal fun OtherAudioRow(preferences: AppPreferences, updateTrigger: Int, actions: SettingsActions) {
    val target = remember(updateTrigger) { preferences.getStorageTarget() }
    val on = remember(updateTrigger) { preferences.isBackupOtherAudioEnabled() }
    val count = remember(updateTrigger) { preferences.getForeignAudioCount() }
    val confirmed = remember(updateTrigger) { preferences.isBackupOtherAudioDriveConfirmed() }
    var asking by rememberSaveable { mutableStateOf(false) }
    if (!DriveRowsRules.otherAudioVisible(count, on)) return
    val subtitle = when (DriveRowsRules.otherAudioSubtitle(target, on, confirmed)) {
        DriveRowsRules.OtherAudioSubtitle.BOTH_OFFER -> pluralStringResource(R.plurals.settings_other_audio_desc_both, count, count)
        DriveRowsRules.OtherAudioSubtitle.DRIVE_OFFER -> pluralStringResource(R.plurals.settings_other_audio_desc_drive, count, count)
        DriveRowsRules.OtherAudioSubtitle.DRIVE_NEEDS_CONFIRM -> stringResource(R.string.settings_other_audio_needs_confirm)
    }
    SettingsToggleRow(
        label = stringResource(R.string.settings_other_audio_label),
        description = subtitle,
        keepDescriptionInline = true,
        checked = on,
        onCheckedChange = { want ->
            if (DriveRowsRules.turnOnNeedsConfirmation(target, want)) asking = true else actions.setBackupOtherAudio(want, confirmDrive = false)
        },
    )
    if (on && target == StorageTarget.DRIVE && !confirmed) {
        TextButton(onClick = { asking = true }) { Text(stringResource(R.string.settings_other_audio_needs_confirm)) }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            text = { Text(stringResource(R.string.settings_other_audio_confirm_text)) },
            confirmButton = {
                TextButton(onClick = { asking = false; actions.setBackupOtherAudio(true, confirmDrive = true) }) {
                    Text(stringResource(R.string.settings_other_audio_confirm_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { asking = false }) { Text(stringResource(R.string.general_cancel)) }
            },
        )
    }
}

/**
 * "N calls deleted from Drive are not uploaded again. [Upload again]" (G16 §4.4, r3 N1): shown while any row is marked; the tap is
 * pinned to the snapshot this row shows ([DriveUploadAgain.Snapshot]). The count is read off the main thread.
 */
@Composable
internal fun UploadAgainRow(updateTrigger: Int, actions: SettingsActions) {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val snapshot by androidx.compose.runtime.produceState<com.baba.callvault.system.storage.DriveUploadAgain.Snapshot?>(null, updateTrigger) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.baba.callvault.system.storage.DriveUploadAgain.snapshot(context) }
    }
    val shown = snapshot?.takeIf { it.count > 0 } ?: return
    NavigationRow(
        icon = androidx.compose.material.icons.Icons.Filled.Cloud,
        label = stringResource(R.string.settings_drive_upload_again_action),
        value = pluralStringResource(R.plurals.settings_drive_upload_again_desc, shown.count, shown.count),
        onClick = {
            actions.uploadAgain(shown)
            // Daily/Weekly: the next scheduled sweep uploads them (no second sweep runs beside it), so say when (round 2, L2).
            if (DriveRowsRules.uploadAgainWaitsForSchedule(com.baba.callvault.data.AppPreferences(context).getSyncScheduleMode())) {
                android.widget.Toast.makeText(context, R.string.settings_drive_upload_again_scheduled, android.widget.Toast.LENGTH_LONG).show()
            }
        },
        showChevron = false,
    )
}

/** "Back up to Drive only on unmetered Wi-Fi" (G16 §4.1, #371, L5 words). */
@Composable
internal fun WifiOnlyRow(preferences: AppPreferences, updateTrigger: Int, actions: SettingsActions) {
    SettingsToggleRow(
        label = stringResource(R.string.settings_drive_wifi_only_label),
        description = stringResource(R.string.settings_drive_wifi_only_desc),
        checked = remember(updateTrigger) { preferences.isDriveWifiOnly() },
        onCheckedChange = { actions.setDriveWifiOnly(it) },
    )
}
