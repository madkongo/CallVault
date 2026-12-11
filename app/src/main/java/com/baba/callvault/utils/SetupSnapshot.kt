/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import android.os.Build
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines

/**
 * One line, written to the always-on setup journal every time a setup screen is shown, saying what the phone looked
 * like at that moment. BabApps item 92: a Pixel 7 reporter was stuck at "Let's get set up" and his report could
 * not say which mode he was in, whether the Wireless debugging setting was readable, whether Shizuku was running
 * or what ROM build it was. Each field answers one of those questions.
 *
 * Nothing here is personal: a screen name, a mode, three Shizuku facts, a Wi-Fi state, the raw value of one system
 * setting and the ROM build. No numbers, names, networks or addresses.
 */
object SetupSnapshot {

    /** Tag for these lines; named in [SetupJournalPolicy] and never thinned there. */
    const val TAG = "CV:SetupScreen"

    /** Tag for mode changes: kept even while the journal is sealed, so a change months later is not lost. */
    const val MODE_TAG = "CV:SetupMode"

    /** Every fact as its typed argument, so the line cannot carry a value the types do not allow (BabApps #484 SJ1). */
    class Facts(
        val screen: Arg,
        /** STANDALONE or SHIZUKU. */
        val mode: Arg,
        /** `adb_wifi_enabled` as read: -1 = the key is absent (hidden), 0 = off, 1 = on. */
        val wirelessDebuggingRaw: Arg,
        val wifi: Arg,
        val romDisplay: Arg,
        val romId: Arg,
        val android: Arg,
        val shizukuInstalled: Arg,
        val shizukuRunning: Arg,
        val shizukuPermission: Arg,
        val recorderConnected: Arg,
    )

    /**
     * The line itself. Pure, so a test can hold it to the facts the reviewer asked for. The ROM display and id come from `Arg.romDisplay()`
     * and `Arg.romBuild()` (dots as colons, as `safeBuild` did); the Android release is not on it, the report's own header prints it
     * ("Android Version", AppLogger.writeReportHeader).
     */
    fun format(f: Facts): SafeLine = SafeLine.of(
        SetupLines.SNAPSHOT, f.screen, f.mode, f.wirelessDebuggingRaw, f.wifi, f.romDisplay, f.romId, f.android,
        f.shizukuInstalled, f.shizukuRunning, f.shizukuPermission, f.recorderConnected,
    )

    /** The screen as the line names it: the three setup screens by name, any other as `a setup screen`. */
    fun screenWord(screen: String): Arg = Arg.line(
        SafeLine.of(
            when (screen) {
                "Disclaimer" -> SetupLines.SNAPSHOT_SCREEN_DISCLAIMER
                "Permissions" -> SetupLines.SNAPSHOT_SCREEN_PERMISSIONS
                "Wizard" -> SetupLines.SNAPSHOT_SCREEN_WIZARD
                else -> SetupLines.SNAPSHOT_SCREEN_OTHER
            },
        ),
    )

    private val UNKNOWN_READ get() = Arg.line(SafeLine.of(SetupLines.SNAPSHOT_UNREAD))

    /** Reads every fact. Each read is its own guard: one that throws becomes "?" and never hides the others. */
    fun collect(context: Context, screen: String): Facts {
        fun <T> read(block: () -> T, typed: (T) -> Arg): Arg = runCatching { typed(block()) }.getOrDefault(UNKNOWN_READ)
        val shizuku = (runCatching { com.baba.callvault.server.ShizukuStatusRead.read(context) }.getOrNull() as? com.baba.callvault.server.ShizukuStatusReading.Known)?.status
        return Facts(
            screen = screenWord(screen),
            mode = read({ AppPreferences(context).getPrivilegedMode() }) { Arg.code(it) },
            wirelessDebuggingRaw = read({ com.baba.callvault.integrations.adb.WirelessDebuggingReading.rawAppOr(context, -1) }) { Arg.status(it) },
            wifi = read({ WifiState.of(context) }) { Arg.code(it) },
            romDisplay = Arg.romDisplay(),
            romId = Arg.romBuild(),
            android = Arg.count(Build.VERSION.SDK_INT),
            shizukuInstalled = read({ ShizukuBackend.isInstalled(context) }) { Arg.flag(it) },
            // One bounded read (BabApps #505): a server that does not answer is "?", never a claim in either direction.
            shizukuRunning = shizuku?.let { Arg.flag(it != com.baba.callvault.server.ShizukuStatus.NOT_RUNNING && it != com.baba.callvault.server.ShizukuStatus.NOT_INSTALLED) } ?: UNKNOWN_READ,
            shizukuPermission = shizuku?.let { Arg.flag(it == com.baba.callvault.server.ShizukuStatus.READY) } ?: UNKNOWN_READ,
            recorderConnected = read({ RecorderConnection.isConnected }) { Arg.flag(it) },
        )
    }

    /** Collects and logs. Call from a worker thread: the reads touch settings and Shizuku. */
    fun record(context: Context, screen: String) {
        runCatching { SetupLog.i(SetupTag.SETUP_SCREEN, format(collect(context, screen))) }
    }

    /**
     * Who asked for a mode change, for the journal: the first caller outside [RecorderBackend] itself, as
     * `Class.method`. A mode that changes by itself (an auto-heal, a stale-state repair) reads differently from
     * one the user chose in Settings, and the journal needs to tell them apart.
     */
    fun triggerOf(stack: Array<StackTraceElement>): String {
        val frame = stack.firstOrNull {
            !it.className.startsWith("com.baba.callvault.server.RecorderBackend") &&
                !it.className.startsWith("com.baba.callvault.utils.SetupSnapshot") &&
                !it.className.startsWith("java.") && !it.className.startsWith("kotlin.") &&
                !it.className.startsWith("dalvik.") && !it.className.startsWith("android.")
        } ?: return "unknown"
        return frame.className.substringAfterLast('.') + "." + frame.methodName
    }
}
