/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.baba.callvault.integrations.adb.AdbSettingsFault
import com.baba.callvault.integrations.adb.AdbSettingsWriter
import com.baba.callvault.integrations.adb.PrefsAppWriteLatch
import com.baba.callvault.integrations.adb.ShutdownWdHook
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * DEBUG BUILDS ONLY (this file is in the debug source set; a release build has neither the class nor the manifest entry).
 * Lets the harness run BabApps #407 (Android 17 QPR3 Beta 3+ refuses the app's own writes of `adb_*` settings) on a phone or
 * emulator that does not refuse them. The answer of each action is in the always-on log (Settings > Debug report, or
 * `adb shell run-as <pkg> cat files/usb_debugging_events.txt`), line "a17 debug: ...".
 *
 *  - `-a com.baba.callvault.debug.A17_BLOCK_ON`  : the app's own `Settings.Global.put*` of an adb_* key now throws the platform's
 *    SecurityException (MANAGE_DEBUGGING), and the app's own READ of adb_wifi_enabled reads 0, as QPR3 redacts it. Shell writes
 *    and reads through the recorder still work, as on a real build.
 *  - `-a com.baba.callvault.debug.A17_BLOCK_OFF` : back to normal.
 *  - `-a com.baba.callvault.debug.A17_FORGET`    : forget what was learnt about this build and the told-once flag.
 *  - `-a com.baba.callvault.debug.A17_SHUTDOWN`  : runs the shutdown hook now, as ACTION_SHUTDOWN would. A real shutdown: `adb shell svc power reboot` (a plain `adb reboot` skips ACTION_SHUTDOWN).
 *  - `-a com.baba.callvault.debug.A17_STATE`     : writes the current state (latch, fault switch).
 *
 * Send with: `adb shell am broadcast -a <action> -n <pkg>/com.baba.callvault.debug.A17WriteBlockDebugReceiver`.
 */
class A17WriteBlockDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val result = goAsync()
        Thread {
            try {
                val line = when (intent.action) {
                    ACTION_BLOCK_ON -> { AdbSettingsFault.set(app, true); SafeLine.of(MiscLines.DBG_A17_BLOCK_ON) }
                    ACTION_BLOCK_OFF -> { AdbSettingsFault.set(app, false); SafeLine.of(MiscLines.DBG_A17_BLOCK_OFF) }
                    ACTION_FORGET -> {
                        com.baba.callvault.integrations.adb.AdbWriteBlockStoreForDebug.forget(app)
                        SafeLine.of(MiscLines.DBG_A17_FORGET)
                    }
                    ACTION_SHUTDOWN -> SafeLine.of(MiscLines.DBG_A17_SHUTDOWN, Arg.code(ShutdownWdHook.run(app)))
                    ACTION_STATE -> SafeLine.of(
                        MiscLines.DBG_A17_STATE,
                        Arg.flag(AdbSettingsFault.isInjected(app)),
                        Arg.code(AdbSettingsWriter.appWriteState(app)),
                        Arg.code(PrefsAppWriteLatch(app).state()),
                        Arg.flag(AdbSettingsWriter.cannotRestoreLater(app)),
                    )
                    else -> SafeLine.of(MiscLines.DBG_UNKNOWN_ACTION)
                }
                TransportTimeline.event(app, SafeLine.of(MiscLines.DBG_A17, Arg.line(line)))
            } finally {
                result.finish()
            }
        }.apply { isDaemon = true; name = "cv-a17-debug" }.start()
    }

    companion object {
        const val ACTION_BLOCK_ON = "com.baba.callvault.debug.A17_BLOCK_ON"
        const val ACTION_BLOCK_OFF = "com.baba.callvault.debug.A17_BLOCK_OFF"
        const val ACTION_FORGET = "com.baba.callvault.debug.A17_FORGET"
        const val ACTION_SHUTDOWN = "com.baba.callvault.debug.A17_SHUTDOWN"
        const val ACTION_STATE = "com.baba.callvault.debug.A17_STATE"
    }
}
