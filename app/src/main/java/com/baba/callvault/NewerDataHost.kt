/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.DataSetAside
import com.baba.callvault.system.NewerDataNotice
import com.baba.callvault.system.openUrl
import com.baba.callvault.system.shareLogFiles
import com.baba.callvault.system.updates.GitHubReleases
import com.baba.callvault.system.updates.UpdateScheduler
import com.baba.callvault.ui.common.DebugReportBuilder
import com.baba.callvault.ui.common.NewerDataGate
import com.baba.callvault.ui.screens.NewerDataScreen
import com.baba.callvault.ui.theme.CallVaultTheme
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What MainActivity and ShareImportActivity draw instead of the app while a database is newer than this build (G17-C): the
 * [NewerDataScreen] card, themed like the app, with its four actions. The work runs on the ACTIVITY's lifecycle scope (never on a
 * composition scope), file and network work on IO. [onRecheck] is called after a set-aside so the activity reads the gate again.
 */
@Composable
internal fun NewerDataHost(activity: ComponentActivity, state: NewerDataGate.State.Newer, onRecheck: () -> Unit) {
    val preferences = AppPreferences(activity)
    val darkTheme = when (preferences.getThemeMode()) {
        AppPreferences.ThemeMode.LIGHT -> false
        AppPreferences.ThemeMode.DARK -> true
        AppPreferences.ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    var preparing by rememberSaveable { mutableStateOf(false) }
    var settingAside by rememberSaveable { mutableStateOf(false) }
    CallVaultTheme(darkTheme = darkTheme, dynamicColor = preferences.isDynamicColorEnabled()) {
        NewerDataScreen(
            state = state,
            isPreparingReport = preparing,
            isSettingAside = settingAside,
            onOpenReleases = { activity.openUrl(GitHubReleases.RELEASES_PAGE_URL) },
            onCheckForUpdates = {
                if (preferences.isUpdateCheckEnabled()) {
                    UpdateScheduler.checkNowByTap(activity)
                    Toast.makeText(activity, R.string.newer_data_check_started, Toast.LENGTH_LONG).show()
                } else {
                    // The user's own switch is kept (Q16): the releases page is the check that needs no permission from it.
                    Toast.makeText(activity, R.string.newer_data_check_off, Toast.LENGTH_LONG).show()
                    activity.openUrl(GitHubReleases.RELEASES_PAGE_URL)
                }
            },
            onSendReport = {
                preparing = true
                activity.lifecycleScope.launch {
                    // A report part that reads a refused database must not crash the one screen meant to report it.
                    val built = runCatchingSuspend { DebugReportBuilder.build(activity) }.getOrNull()
                    preparing = false
                    val report = built?.first
                    if (report != null) activity.shareLogFiles(listOfNotNull(report, built.second))
                    else Toast.makeText(activity, R.string.settings_bugreport_share_empty, Toast.LENGTH_LONG).show()
                }
            },
            onSetAside = { dbs ->
                settingAside = true
                activity.lifecycleScope.launch {
                    val outcomes = withContext(Dispatchers.IO) { dbs.map { DataSetAside.setAside(activity, it) } }
                    settingAside = false
                    if (outcomes.all { it is DataSetAside.Outcome.Done }) {
                        NewerDataNotice.cancel(activity)
                    } else {
                        Toast.makeText(activity, R.string.newer_data_set_aside_failed, Toast.LENGTH_LONG).show()
                    }
                    // Either way the gate is read again: a database set aside opens as a new library, one that was not stays refused.
                    onRecheck()
                }
            },
        )
    }
}
