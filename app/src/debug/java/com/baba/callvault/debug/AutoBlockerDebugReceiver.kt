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
import com.baba.callvault.integrations.adb.AutoBlocker
import com.baba.callvault.integrations.adb.AutoBlockerFault
import com.baba.callvault.integrations.adb.AutoBlockerNotice
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * DEBUG BUILDS ONLY (this file is in the debug source set; a release build has neither the class nor the manifest entry).
 * Lets the harness run BabApps #418 (Samsung Auto Blocker turns USB and Wireless debugging off) on a phone or emulator that has
 * none. It replaces only the READ of Samsung's key and of its package; the stand-down, the notice, the Home card and the
 * resume are the real ones. The answer of each action is in the always-on log, line "auto blocker debug: ...".
 *
 *  - `-a com.baba.callvault.debug.AUTO_BLOCKER_ON`         : the key reads 1 (confirmed).
 *  - `-a com.baba.callvault.debug.AUTO_BLOCKER_OFF`        : the key reads 0 (the block has cleared).
 *  - `-a com.baba.callvault.debug.AUTO_BLOCKER_UNREADABLE` : the key cannot be read (add `--ez package true` to fake Samsung's package
 *    too; without it the real probe answers). The verdict then rests on our own undone switch-on and the paired off.
 *  - `-a com.baba.callvault.debug.AUTO_BLOCKER_REAL`       : no fake, the real reads again.
 *  - `-a com.baba.callvault.debug.AUTO_BLOCKER_FORGET`     : forget the symptom, the shell memory and the told-once state, and take the notification down.
 *  - `-a com.baba.callvault.debug.AUTO_BLOCKER_STATE`      : write the current verdict and run the notice once.
 *  - `-a com.baba.callvault.debug.AUTO_BLOCKER_SHELL --ei blocked 1 --ei auto 1 --ei main 1` : what the SHELL reads for the three keys (design
 *    W1-G04 §2.3; leave an extra out for "unreadable", `--ez clear true` to remove the fake), then one shell read is taken at once. Only the
 *    read is replaced; the verdict (ARMED_WARN / CONFIRMED), the 4740 notice and the stand-down are the real ones.
 *
 * Send with: `adb shell am broadcast -a <action> -n <pkg>/com.baba.callvault.debug.AutoBlockerDebugReceiver`.
 */
class AutoBlockerDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val result = goAsync()
        Thread {
            try {
                val line = when (intent.action) {
                    ACTION_ON -> { AutoBlockerFault.set(app, AutoBlockerFault.ON); SafeLine.of(MiscLines.DBG_AB_FAKE_ON) }
                    ACTION_OFF -> { AutoBlockerFault.set(app, AutoBlockerFault.OFF); SafeLine.of(MiscLines.DBG_AB_FAKE_OFF) }
                    ACTION_UNREADABLE -> {
                        AutoBlockerFault.set(app, AutoBlockerFault.UNREADABLE)
                        // The package is faked only when asked (extra "package" = true); otherwise the real probe answers.
                        AutoBlockerFault.setFakePackage(app, intent.getBooleanExtra("package", false))
                        SafeLine.of(if (intent.getBooleanExtra("package", false)) MiscLines.DBG_AB_FAKE_UNREADABLE_FAKED else MiscLines.DBG_AB_FAKE_UNREADABLE_REAL)
                    }
                    ACTION_REAL -> { AutoBlockerFault.set(app, null); AutoBlockerFault.setFakePackage(app, false); SafeLine.of(MiscLines.DBG_AB_REAL) }
                    ACTION_FORGET -> {
                        AutoBlocker.forgetForDebug(app)
                        SilentFailureNotifier.clearAutoBlocker(app)
                        SafeLine.of(MiscLines.DBG_AB_FORGET)
                    }
                    ACTION_STATE -> SafeLine.of(MiscLines.DBG_AB_STATE, Arg.line(AutoBlocker.reportSafeLine(app)), Arg.code(AutoBlockerNotice.evaluate(app)))
                    ACTION_SHELL -> {
                        fun extra(k: String): Int? = if (intent.hasExtra(k)) intent.getIntExtra(k, -1).takeIf { it >= 0 } else null
                        if (intent.getBooleanExtra("clear", false)) AutoBlockerFault.setShell(app, null, null, null)
                        else AutoBlockerFault.setShell(app, extra("blocked") ?: -1, extra("auto"), extra("main"))
                        AutoBlocker.recordShellRead(app, force = true)
                        SafeLine.of(
                            MiscLines.DBG_AB_SHELL,
                            Arg.line(AutoBlocker.lastShellRead(app)?.let(AutoBlocker::shellLine) ?: SafeLine.of(MiscLines.DBG_AB_SHELL_NONE)),
                            Arg.code(AutoBlockerNotice.evaluate(app)),
                        )
                    }
                    else -> SafeLine.of(MiscLines.DBG_UNKNOWN_ACTION)
                }
                // A fake changes what the very next tick says: run the notice now, so a run need not wait a minute.
                if (intent.action == ACTION_ON || intent.action == ACTION_OFF || intent.action == ACTION_UNREADABLE || intent.action == ACTION_REAL) {
                    AutoBlocker.applyKeyChange(app)
                    AutoBlockerNotice.evaluate(app)
                }
                TransportTimeline.event(app, SafeLine.of(MiscLines.DBG_AB, Arg.line(line)))
            } finally {
                result.finish()
            }
        }.apply { isDaemon = true; name = "cv-auto-blocker-debug" }.start()
    }

    companion object {
        const val ACTION_ON = "com.baba.callvault.debug.AUTO_BLOCKER_ON"
        const val ACTION_OFF = "com.baba.callvault.debug.AUTO_BLOCKER_OFF"
        const val ACTION_UNREADABLE = "com.baba.callvault.debug.AUTO_BLOCKER_UNREADABLE"
        const val ACTION_REAL = "com.baba.callvault.debug.AUTO_BLOCKER_REAL"
        const val ACTION_FORGET = "com.baba.callvault.debug.AUTO_BLOCKER_FORGET"
        const val ACTION_STATE = "com.baba.callvault.debug.AUTO_BLOCKER_STATE"
        const val ACTION_SHELL = "com.baba.callvault.debug.AUTO_BLOCKER_SHELL"
    }
}
