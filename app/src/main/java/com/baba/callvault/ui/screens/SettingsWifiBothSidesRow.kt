/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.ModeCapability
import com.baba.callvault.services.recording.VoipToggleEffects

/**
 * "Record Wi-Fi calls with both sides" (G02-D3, D3-1, BabApps #393). On by default; it is the user's way out of the loopback policy being armed for phone
 * calls. Its effect, in the row's own words: on, a Wi-Fi call whose other side is missing from the call source is recorded from the phone's call playback;
 * off, such a call is saved with the user's side only and is declared so. Nothing is recorded outside the calls the user records either way.
 *
 * Greyed out (with the reason) where app-call capture does not exist, below Android 14, by the capability check. The caller shows it only in a build that
 * has the Wi-Fi-call switch ([com.baba.callvault.services.recording.callswitch.CallSwitchEnable]): in any other build the setting would do nothing.
 */
@Composable
internal fun WifiBothSidesRow() {
    val context = LocalContext.current
    val prefs = remember { AppPreferences(context) }
    var checked by remember { mutableStateOf(prefs.isWifiBothSidesEnabled()) }
    val supported = capabilityAvailable(ModeCapability.VOIP_RECORDING)
    val unsupportedNote = unavailableReason(ModeCapability.VOIP_RECORDING)
    SettingsToggleRow(
        icon = Icons.Filled.Wifi,
        label = stringResource(R.string.settings_wifi_both_sides_label),
        description = unsupportedNote ?: stringResource(R.string.settings_wifi_both_sides_description),
        checked = checked && supported,
        enabled = supported,
        onCheckedChange = { on ->
            checked = on
            VoipToggleEffects.applyWifiBothSides(context, on)
        },
    )
}
