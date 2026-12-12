/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.ui.common.rememberResumeCount
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Link
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.baba.callvault.server.ModeSwitchRunner
import com.baba.callvault.server.SwitchState
import com.baba.callvault.ui.common.ModeSwitchHost
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.server.ShizukuStatus

/**
 * Where CallVault's privileges come from, and whether that source is working right now.
 *
 * Shown to everyone, but written for the person who has Shizuku: standalone is the default and needs no
 * explanation here — its readiness is what the setup wizard is about. What this adds is an honest
 * answer to "is the other way available, and is it working?", which is otherwise invisible.
 *
 * The status is read on each recomposition rather than observed: Shizuku's server can stop at any time
 * (it does not survive a reboot), and a cached "ready" would be a lie the moment it did.
 */
@Composable
fun PrivilegedModeSubSection(onModeChanged: () -> Unit = {}) {
    val context = LocalContext.current
    val prefs = remember { AppPreferences(context) }

    // Bumped to re-read after anything that could change the answer.
    var refresh by remember { mutableIntStateOf(0) }

    // The switch belongs to the process, not to this screen (W3-G05 §2.1, N2-039): a rotation keeps the dialog, and the toggle
    // stays disabled while one runs, so a second switch cannot overlap it.
    val switchState by ModeSwitchRunner.state.collectAsStateWithLifecycle()
    val switchRunning = switchState is SwitchState.Running

    // Also on coming back: Shizuku is started (or stopped) in its own app, so leaving to do it is the usual case.
    val resumes = rememberResumeCount()
    val mode = remember(refresh, resumes) { prefs.getPrivilegedMode() }
    // Off the main thread: a hung Shizuku server blocks a binder read for as long as it is hung (BabApps #505).
    val reading by com.baba.callvault.ui.common.rememberShizukuStatusReading(refresh, resumes)
    val status = (reading as? com.baba.callvault.server.ShizukuStatusReading.Known)?.status
    OnShizukuPermissionAnswer { refresh++ }

    SettingsToggleRow(
        icon = Icons.Filled.Link,
        label = stringResource(R.string.settings_shizuku_mode),
        description = stringResource(
            when (status) {
                null -> if (reading is com.baba.callvault.server.ShizukuStatusReading.Checking) R.string.g505_shizuku_checking else R.string.g505_shizuku_not_answering
                // Only worth offering when it could actually work. Saying "use Shizuku" to someone who
                // does not have it is an instruction to go and install a second app, which is precisely
                // the trade CallVault exists to avoid — so it is described, not urged.
                ShizukuStatus.NOT_INSTALLED -> R.string.settings_shizuku_not_installed
                ShizukuStatus.NOT_RUNNING -> R.string.settings_shizuku_not_running
                ShizukuStatus.NO_PERMISSION -> R.string.settings_shizuku_no_permission
                ShizukuStatus.READY -> R.string.settings_shizuku_ready
                ShizukuStatus.NOT_ANSWERING -> R.string.g505_shizuku_not_answering
            }
        ),
        // The status line is the longest description in Settings and it grows when Shizuku is
        // unhappy, so it gets the full width instead of the narrow column beside the switch.
        descriptionBelow = true,
        checked = mode == PrivilegedMode.SHIZUKU,
        // Leaving Shizuku mode stays possible while the status is unknown: the switch must work when Shizuku never answers.
        enabled = !switchRunning && ((status != null && status != ShizukuStatus.NOT_INSTALLED) || mode == PrivilegedMode.SHIZUKU),
        onCheckedChange = { wantShizuku ->
            // Off the main thread and off this screen: the runner owns the transaction (gate, teardown, bring-up, restore),
            // and "the switch is finished" stays one decision, RecorderBackend.completeSwitch.
            ModeSwitchRunner.request(context, if (wantShizuku) PrivilegedMode.SHIZUKU else PrivilegedMode.STANDALONE)
        }
    )

    ModeSwitchHost(onSettled = {
        refresh++
        // The rest of the screen greys and un-greys by mode; tell it the mode changed.
        onModeChanged()
    })

    // Only when it is the one thing standing in the way. In either mode (W3-G05 §2.3): a switch to Shizuku without its
    // permission now asks and changes nothing, so the grant has to be reachable from built-in mode too.
    if (status == ShizukuStatus.NO_PERMISSION) {
        NavigationRow(
            icon = Icons.Filled.Key,
            label = stringResource(R.string.settings_shizuku_grant),
            value = "",
            supporting = stringResource(R.string.settings_shizuku_grant_description),
            onClick = {
                ShizukuBackend.requestPermission()
                refresh++
            }
        )
    }
}
