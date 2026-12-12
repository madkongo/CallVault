/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import com.baba.callvault.R
import com.baba.callvault.integrations.adb.FirstUnlock
import com.baba.callvault.system.wirelessDebuggingRowPendingIntent

/**
 * BabApps #554 (b)/(d): the truthful words and the actions for the Wi-Fi notices. Pure where it decides (tested by
 * ReadinessNoticeTest); the Context parts only read what the decision needs.
 */
object ReadinessWifiWords {

    /** Which (b)(i)/(ii)/(iii) branch NEEDS_WIFI_TO_RESTART is in. */
    enum class RestartWords { RESTARTED, NO_PROOF, TODAY }

    /**
     * (i) offline recording on and the boot count differs from the boot the listener was last seen armed in: a restart is proven;
     * (ii) offline on with no such proof (either count unreadable, or the same boot); (iii) offline off: today's text, true there.
     */
    fun restartWords(offlineOn: Boolean, armedBoot: Int?, nowBoot: Int?): RestartWords = when {
        !offlineOn -> RestartWords.TODAY
        armedBoot != null && nowBoot != null && armedBoot >= 0 && nowBoot >= 0 && armedBoot != nowBoot -> RestartWords.RESTARTED
        else -> RestartWords.NO_PROOF
    }

    @StringRes
    fun restartTitle(w: RestartWords): Int? = when (w) {
        RestartWords.RESTARTED -> R.string.readiness_restart_title
        RestartWords.NO_PROOF -> R.string.readiness_until_wifi_title
        RestartWords.TODAY -> null
    }

    @StringRes
    fun restartText(w: RestartWords): Int? = when (w) {
        RestartWords.RESTARTED -> R.string.readiness_restart_text
        RestartWords.NO_PROOF -> R.string.readiness_until_wifi_text
        RestartWords.TODAY -> null
    }

    /** The NEEDS_WIFI family: off Wi-Fi with no way back for the recorder. */
    fun isNeedsWifi(n: ReadinessNotice): Boolean =
        n == ReadinessNotice.NEEDS_WIFI || n == ReadinessNotice.NEEDS_WIFI_TO_RESTART || n == ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED

    /** recording_error_start_failed split (S-8, S-9); anything else keeps today's text (opening CallVault does help there). */
    @StringRes
    fun startFailedText(n: ReadinessNotice?, refusalLatched: Boolean): Int = when {
        n != null && isNeedsWifi(n) -> R.string.recording_error_start_failed_no_wifi
        n == ReadinessNotice.WIFI_UP_ALLOW_PROMPT || refusalLatched -> R.string.recording_error_start_failed_allow_wifi
        else -> R.string.recording_error_start_failed
    }

    /** D2's first button: "Allow this Wi-Fi" only where the app's own write works; otherwise only "Open Wireless debugging". */
    fun offersAllowButton(appWriteRefused: Boolean): Boolean = !appWriteRefused

    // ---- Context side ----

    fun armedBoot(context: Context): Int? = prefs(context).getInt(KEY_ARMED_BOOT, -1).takeIf { it >= 0 }

    /** Fed by the keep-alive tick: the boot in which the loopback listener was last seen armed. Written only when it changes. */
    fun noteArmed(context: Context) {
        val now = FirstUnlock.bootCount(context).takeIf { it >= 0 } ?: return
        if (armedBoot(context) != now) prefs(context).edit().putInt(KEY_ARMED_BOOT, now).apply()
    }

    fun restartWordsNow(context: Context, offlineOn: Boolean): RestartWords =
        restartWords(offlineOn, armedBoot(context), FirstUnlock.bootCount(context).takeIf { it >= 0 })

    /** D1/D2 actions on the keep-alive notice (same id; it updates silently, D3). */
    fun addActions(context: Context, loc: Context, builder: NotificationCompat.Builder, notice: ReadinessNotice) {
        when {
            notice == ReadinessNotice.NEEDS_WIFI_TO_RESTART ->
                builder.addAction(0, loc.getString(R.string.readiness_action_wifi_settings), wifiSettingsIntent(context))
            notice == ReadinessNotice.WIFI_UP_ALLOW_PROMPT -> {
                if (offersAllowButton(appWriteRefused(context))) {
                    builder.addAction(0, loc.getString(R.string.readiness_action_allow_wifi), WirelessDebuggingActionReceiver.pendingIntent(context))
                }
                builder.addAction(0, loc.getString(R.string.readiness_action_open_wireless_debugging), context.wirelessDebuggingRowPendingIntent(REQ_OPEN_WD))
            }
        }
    }

    /** The app's own write is refused for good; unreadable reads as not refused (both buttons), said once (sf L5). */
    private fun appWriteRefused(context: Context): Boolean = runCatching {
        com.baba.callvault.integrations.adb.AdbSettingsWriter.appWriteState(context) == com.baba.callvault.integrations.adb.AppWriteState.BLOCKED
    }.getOrElse {
        if (!wordsUnreadableSaid) {
            wordsUnreadableSaid = true
            com.baba.callvault.utils.SetupLog.w(
                com.baba.callvault.utils.SetupTag.ADB_SHELL,
                com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.TrustLines.TW_WORDS),
            )
        }
        false
    }

    @Volatile private var wordsUnreadableSaid = false

    /** The Home card S-13's tap: Allow this Wi-Fi when the app may write, else Wireless debugging itself (H-2). */
    fun cardAllow(context: Context) {
        val pi = if (offersAllowButton(appWriteRefused(context))) WirelessDebuggingActionReceiver.pendingIntent(context)
        else context.wirelessDebuggingRowPendingIntent(REQ_OPEN_WD)
        runCatching { pi.send() }
    }

    /** Settings.Panel.ACTION_WIFI (Android 10+), falling back to the Wi-Fi settings screen. */
    fun wifiSettingsIntent(context: Context): PendingIntent {
        val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = intent.resolveActivity(context.packageManager) != null
        val use = if (resolved) intent else Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(context, REQ_WIFI, use, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private const val FILE = "cv_readiness_wifi"
    private const val KEY_ARMED_BOOT = "armed_boot"
    private const val REQ_WIFI = 5541
    private const val REQ_OPEN_WD = 5542
}
