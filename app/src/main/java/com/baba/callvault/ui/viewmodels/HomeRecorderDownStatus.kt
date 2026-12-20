/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.ReadinessNoticeText

/**
 * The named cause the recorder is down for, using the notification's own rule ([ReadinessNoticeText.current]),
 * so the card never says "Ready" under a notification that says "Calls aren't being recorded" (review C97).
 * Both modes: Shizuku mode's causes come from the same rule (G07-B §3.2). A live recorder is flagged only when the same rule says
 * NEEDS_WIFI over it: connected, but Wi-Fi gone with USB debugging off, so it cannot outlive adbd (#115, G04-D). Moved out of
 * HomeViewModel (FILE_SIZE, C182).
 */
internal fun recorderDownHomeStatus(appContext: Context, preferences: AppPreferences): HomeViewModel.HomeStatus? = runCatching {
    if (RecorderConnection.isConnected) {
        return@runCatching if (ReadinessNoticeText.current(appContext, ready = true) == ReadinessNotice.NEEDS_WIFI) needsWifiStatus(com.baba.callvault.services.recording.ReadinessWifiWords.restartWordsNow(appContext, preferences.isOfflineRecordingEnabled())) else null
    }
    val notice = ReadinessNoticeText.current(appContext, ready = false)
    // A possible Auto Blocker (message only) names the generic "stuck" card; every named cause keeps its own (BabApps #418).
    val maybeAutoBlocker = notice == ReadinessNotice.STUCK &&
        com.baba.callvault.integrations.adb.AutoBlocker.cachedVerdict() == com.baba.callvault.integrations.adb.AutoBlockerVerdict.INFERRED
    if (maybeAutoBlocker) return@runCatching HomeViewModel.HomeStatus.AUTO_BLOCKER_MAYBE
    HomeViewModel.statusForNotice(
        notice,
        usbDebuggingOn = notice == ReadinessNotice.WD_OFF_BY_USER && AdbShell.usbDebuggingState(appContext).isOn,
        autoBlockerInferred = com.baba.callvault.integrations.adb.AutoBlocker.cachedVerdict() != com.baba.callvault.integrations.adb.AutoBlockerVerdict.CONFIRMED,
        askingWho = com.baba.callvault.integrations.adb.WdLedger.of(appContext).wish == com.baba.callvault.integrations.adb.UserWdWish.ASKING,
        recorderDownAlerted = com.baba.callvault.services.recording.RecorderDownState.alerted,
        restartWords = com.baba.callvault.services.recording.ReadinessWifiWords.restartWordsNow(appContext, preferences.isOfflineRecordingEnabled()),
        usbNotHolding = notice == ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED && com.baba.callvault.integrations.adb.UsbHoldsAdbdProbe.showsAdvice(appContext),
    )
}.getOrNull()
