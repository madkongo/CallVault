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
import com.baba.callvault.data.DataRestore
import com.baba.callvault.data.DataSetAside
import com.baba.callvault.data.RestoreRestart
import com.baba.callvault.data.SchemaGuard
import com.baba.callvault.system.NewerDataNotice
import com.baba.callvault.system.openUrl
import com.baba.callvault.system.shareLogFiles
import com.baba.callvault.system.updates.GitHubReleases
import com.baba.callvault.system.updates.UpdateScheduler
import com.baba.callvault.ui.common.DebugReportBuilder
import com.baba.callvault.ui.common.NewerDataGate
import com.baba.callvault.ui.screens.AsideOfferScreen
import com.baba.callvault.ui.screens.NewerDataScreen
import com.baba.callvault.ui.screens.restartWaitText
import com.baba.callvault.ui.theme.CallVaultTheme
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What MainActivity and ShareImportActivity draw instead of the app while a database is refused (G17-C): the [NewerDataScreen] card
 * (newer, or held), or the [AsideOfferScreen] (data put aside earlier that this build can bring back). Themed like the app. The work
 * runs on the ACTIVITY's lifecycle scope (never on a composition scope), file and network work on IO. [onRecheck] is called after
 * every act so the activity reads the gate again.
 */
@Composable
internal fun NewerDataHost(activity: ComponentActivity, state: NewerDataGate.State.Card, onRecheck: () -> Unit) {
    val preferences = AppPreferences(activity)
    val darkTheme = when (preferences.getThemeMode()) {
        AppPreferences.ThemeMode.LIGHT -> false
        AppPreferences.ThemeMode.DARK -> true
        AppPreferences.ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    var preparing by rememberSaveable { mutableStateOf(false) }
    var busy by rememberSaveable { mutableStateOf(false) }
    val sendReport: () -> Unit = {
        preparing = true
        activity.lifecycleScope.launch {
            // A report part that reads a refused database must not crash the one screen meant to report it.
            val built = runCatchingSuspend { DebugReportBuilder.build(activity) }.getOrNull()
            preparing = false
            val report = built?.first
            if (report != null) activity.shareLogFiles(listOfNotNull(report, built.second))
            else Toast.makeText(activity, R.string.settings_bugreport_share_empty, Toast.LENGTH_LONG).show()
        }
    }
    val setAside: (Set<SchemaGuard.Db>) -> Unit = { dbs ->
        busy = true
        activity.lifecycleScope.launch {
            val outcomes = withContext(Dispatchers.IO) { dbs.map { DataSetAside.setAside(activity, it) } }
            busy = false
            if (outcomes.all { it is DataSetAside.Outcome.Done }) NewerDataNotice.cancel(activity)
            else Toast.makeText(activity, R.string.newer_data_set_aside_failed, Toast.LENGTH_LONG).show()
            // Either way the gate is read again: a database set aside opens as a new library, one that was not stays refused.
            onRecheck()
        }
    }
    CallVaultTheme(darkTheme = darkTheme, dynamicColor = preferences.isDynamicColorEnabled()) {
        when (state) {
            is NewerDataGate.State.Offer -> AsideOfferScreen(
                state = state,
                isBusy = busy,
                onBringBack = { offer ->
                    busy = true
                    activity.lifecycleScope.launch {
                        val outcome = withContext(Dispatchers.IO) { DataRestore.restore(activity, offer, setCurrentAsideFirst = true) }
                        busy = false
                        Toast.makeText(activity, restoreMessage(outcome), Toast.LENGTH_LONG).show()
                        onRecheck()
                    }
                },
                onNotNow = {
                    activity.lifecycleScope.launch {
                        withContext(Dispatchers.IO) { runCatchingSuspend { DataRestore.dismiss(activity, state.offers) } }
                        NewerDataNotice.cancel(activity)
                        // The damaged-library notice told of this card, which the user has now seen (r3: its own slot, 4750).
                        NewerDataNotice.cancelLibrary(activity)
                        onRecheck()
                    }
                },
                onSendReport = sendReport,
                isPreparingReport = preparing,
                readReadiness = { withContext(Dispatchers.IO) { RestoreRestart.read(activity) } },
                onRestart = {
                    busy = true
                    activity.lifecycleScope.launch {
                        // Checked again on IO right before the process ends; on success this process does not come back here.
                        val result = withContext(Dispatchers.IO) { RestoreRestart.restart(activity) }
                        busy = false
                        (result as? RestoreRestart.Readiness.Waiting)?.why?.let(::restartWaitText)
                            ?.let { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() }
                        onRecheck()
                    }
                },
            )
            is NewerDataGate.State.Newer, is NewerDataGate.State.Held -> NewerDataScreen(
                state = state,
                isPreparingReport = preparing,
                isSettingAside = busy,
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
                onTryAgain = {
                    activity.lifecycleScope.launch {
                        // The files are read again from scratch: a pending step may finish now, an open may succeed now.
                        withContext(Dispatchers.IO) { state.dbsShown().forEach { db -> runCatchingSuspend { SchemaGuard.recheck(activity, db) } } }
                        onRecheck()
                    }
                },
                onSendReport = sendReport,
                onSetAside = setAside,
            )
        }
    }
}

private fun restoreMessage(outcome: DataRestore.Outcome): Int = when (outcome) {
    DataRestore.Outcome.Done -> R.string.aside_restore_done
    DataRestore.Outcome.Staged -> R.string.aside_restore_later
    DataRestore.Outcome.CurrentInTheWay, is DataRestore.Outcome.Failed -> R.string.aside_restore_failed
}

private fun NewerDataGate.State.Card.dbsShown(): Set<SchemaGuard.Db> = when (this) {
    is NewerDataGate.State.Newer -> dbs.keys
    is NewerDataGate.State.Held -> dbs
    is NewerDataGate.State.Offer -> offers.map { it.db }.toSet()
}
