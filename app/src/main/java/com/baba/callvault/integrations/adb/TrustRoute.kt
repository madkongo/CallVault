/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrustLines

/**
 * BabApps #554 M-1: which transport the app's ADB connection and the recorder's launch rode. R8 writes Wireless debugging 0,
 * which kicks every TLS transport (F15): it is safe only when BOTH ride the plain loopback tcpip listener. A listener that
 * merely exists proves nothing (a relaunch may have fallen back to Wireless debugging).
 *
 * The recorder's route is noted when the app's own launch connects, in a small file keyed by the boot count: the recorder
 * outlives the app, and only the app launches it in standalone mode, so the last launch of this boot is the recorder's.
 */
object TrustRoute {
    private const val FILE = "cv_trust_route"
    private const val KEY_BOOT = "boot"
    private const val KEY_LOOPBACK = "loopback"

    /** The app's live connection is to 127.0.0.1 on the classic tcpip listener's port (not a Wireless-debugging port). */
    fun appOnLoopback(context: Context): Boolean {
        val mgr = AdbConnectionManager.getInstance(context)
        if (!mgr.isConnected) return false
        val port = mgr.lastConnectedPort ?: return false
        val host = mgr.lastConnectedHost
        return (host == null || host == "127.0.0.1" || host == "localhost") && port == AdbShell.adbdTcpPort()
    }

    /** At the launch that connected: the recorder now rides what the app rides. */
    fun noteLaunch(context: Context) {
        val boot = FirstUnlock.bootCount(context)
        val ok = runCatching {
            context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putInt(KEY_BOOT, boot).putBoolean(KEY_LOOPBACK, appOnLoopback(context)).commit()
        }.getOrDefault(false)
        if (!ok) SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(TrustLines.TW_ROUTE_NOT_STORED))
    }

    /** The recorder was launched over loopback in THIS boot. Unknown (another boot, nothing stored) is no. */
    fun recorderOnLoopback(context: Context): Boolean {
        val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return p.getInt(KEY_BOOT, Int.MIN_VALUE) == FirstUnlock.bootCount(context) && p.getBoolean(KEY_LOOPBACK, false)
    }
}
