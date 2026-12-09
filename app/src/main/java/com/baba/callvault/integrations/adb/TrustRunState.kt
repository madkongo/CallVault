/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrustLines

/** BabApps #554: the last run, in memory, for the debug-report header line. */
object TrustRunState {
    @Volatile private var last: Pair<TrustOutcome, Long>? = null

    fun note(outcome: TrustOutcome, atElapsed: Long) { last = outcome to atElapsed }

    /** "Trusted Wi-Fi: setting=… (unset/on/off), reconnect mode=…, approved by CallVault=N, last run=… … s ago". */
    fun header(effective: Boolean, explicit: Boolean?, reconnect: Boolean?, approved: Int, nowElapsed: Long): SafeLine {
        val choice = when (explicit) { null -> TrustChoice.UNSET; true -> TrustChoice.ON; false -> TrustChoice.OFF }
        val l = last ?: return SafeLine.of(TrustLines.TW_HEADER_NEVER, Arg.flag(effective), Arg.code(choice), Arg.code(Tri.of(reconnect)), Arg.count(approved))
        return SafeLine.of(
            TrustLines.TW_HEADER, Arg.flag(effective), Arg.code(choice), Arg.code(Tri.of(reconnect)), Arg.count(approved),
            Arg.code(l.first), Arg.count(((nowElapsed - l.second) / 1000).toInt().coerceAtLeast(0)),
        )
    }

    /** The last snapshot's reconnect-mode reading (null until one was read). */
    @Volatile var lastReconnect: Boolean? = null

    /** The value of the report's "Trusted Wi-Fi" line (ReportSettingsBlock), from the stored choice and this process's last run. */
    fun reportValue(p: com.baba.callvault.data.AppPreferences, nowElapsed: Long): String =
        header(
            p.isWifiNetworkAutoApproveEnabled(), p.wifiTrustExplicit(), lastReconnect,
            p.getApprovedAccessPointKeys(System.currentTimeMillis()).size, nowElapsed,
        ).render().substringAfter("Trusted Wi-Fi: ")

    internal fun forgetForTest() { last = null; lastReconnect = null }
}

enum class TrustChoice(override val logKey: String) : com.baba.callvault.utils.safelog.LogKeyed { UNSET("unset"), ON("on"), OFF("off") }

/**
 * BabApps #554 quirk WD_SETTING_KEPT_OFF_WIFI: the switch reads on with no Wi-Fi on two keep-alive ticks at least 60 s apart
 * (Android keeps it served off Wi-Fi: reconnect behaviour). Per boot, in memory; fed by the keep-alive tick.
 */
object WdKeptOffWifiQuirk {
    const val APART_MS = 60_000L
    @Volatile private var boot = Int.MIN_VALUE
    @Volatile private var firstAt = -1L
    @Volatile private var seen = false

    /** One tick's reading. Returns true exactly when the quirk is first concluded this boot (the caller logs TW_QUIRK once). */
    @Synchronized
    fun tick(bootCount: Int, wdOn: Boolean?, wifiConnected: Boolean?, nowElapsed: Long): Boolean {
        if (bootCount != boot) { boot = bootCount; firstAt = -1L; seen = false }
        if (seen) return false
        if (wdOn != true || wifiConnected != false) { firstAt = -1L; return false }
        if (firstAt < 0) { firstAt = nowElapsed; return false }
        if (nowElapsed - firstAt < APART_MS) return false
        seen = true
        return true
    }

    fun seenThisBoot(bootCount: Int): Boolean = seen && boot == bootCount

    internal fun forgetForTest() { boot = Int.MIN_VALUE; firstAt = -1L; seen = false }
}

/**
 * BabApps #554 L-2 / M-5: [TrustBootMemo] in a small private file, so an OEM kill of the app does not forget "the sync does not
 * work this boot" or how often a network was tried. The tries hold salted keys only ([BssidPrivacy]), at most [MAX_KEYS].
 */
internal class PrefsTrustBootMemo(context: android.content.Context, private val p: com.baba.callvault.data.AppPreferences) : TrustBootMemo {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE)

    private fun at(boot: Int) {
        if (prefs.getInt(K_BOOT, Int.MIN_VALUE) != boot) prefs.edit().clear().putInt(K_BOOT, boot).apply()
    }

    private fun key(bssid: String) = K_TRY + com.baba.callvault.server.BssidPrivacy.key(bssid, p.getAccessPointKeySalt())

    @Synchronized override fun hiddenServer(boot: Int): Boolean { at(boot); return prefs.getBoolean(K_HIDDEN, false) }

    @Synchronized override fun noteHiddenServer(boot: Int) { at(boot); prefs.edit().putBoolean(K_HIDDEN, true).apply() }

    @Synchronized override fun tries(boot: Int, bssid: String): Int { at(boot); return prefs.getInt(key(bssid), 0) }

    @Synchronized override fun noteTry(boot: Int, bssid: String) {
        at(boot)
        if (prefs.all.keys.count { it.startsWith(K_TRY) } >= MAX_KEYS) return // bounded: a busy boot stops counting, never grows
        prefs.edit().putInt(key(bssid), prefs.getInt(key(bssid), 0) + 1).apply()
    }

    private companion object {
        const val FILE = "cv_wifi_trust_boot"
        const val K_BOOT = "boot"
        const val K_HIDDEN = "hidden_server"
        const val K_TRY = "try_"
        const val MAX_KEYS = 64
    }
}
