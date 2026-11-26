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
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.server.RecorderConnection
import java.io.File

/**
 * DEBUG BUILDS ONLY: the measurement probe for BabApps #454 (G04-A round 6, step 0). The answer of each action is in the always-on log
 * (Settings > Debug report), line "wd probe: ...", and in logcat tag CvWdProbe.
 *
 *  - `-a com.baba.callvault.debug.WD_PROBE --es act observer|external|sigterm|all|status`: runs that action in the recorder (needs a live recorder).
 *  - `-a com.baba.callvault.debug.WD_PROBE_READ`: the APP reads the copy the recorder wrote into this app's external files folder and logs size, last line, or the failure.
 *
 * Send with: `adb shell am broadcast -a <action> [--es act <x>] -n <pkg>/com.baba.callvault.debug.WdProbeDebugReceiver`.
 */
class WdProbeDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val action = intent.action
        val act = intent.getStringExtra("act") ?: "status"
        val result = goAsync()
        Thread {
            try {
                val line = if (action == "com.baba.callvault.debug.WD_PROBE_READ") readCopy(app) else askRecorder(act)
                TransportTimeline.event(app, "wd probe: $line")
            } finally {
                result.finish()
            }
        }.apply { isDaemon = true; name = "cv-wd-probe-debug" }.start()
    }

    private fun askRecorder(act: String): String {
        val recorder = RecorderConnection.service ?: return "no recorder connected"
        return when (val r = BoundedCall.run("cv-wd-probe", 8_000L) { recorder.wdProbe(act) }) {
            is BoundedResult.Done -> "$act -> ${r.value}"
            is BoundedResult.Threw -> "$act threw ${r.error.javaClass.simpleName} (an older recorder has no probe)"
            BoundedResult.TimedOut, BoundedResult.Busy -> "$act timed out"
            BoundedResult.NoValue -> "$act gave no value"
        }
    }

    private fun readCopy(app: Context): String {
        val dir = app.getExternalFilesDir(null) ?: return "app read: no external files dir"
        val file = File(dir, "callvault-wd-probe.txt")
        return try {
            val text = file.readText()
            "app read OK: ${text.length} chars, ${text.lines().count { it.isNotBlank() }} lines, last: ${text.trim().lines().lastOrNull()?.take(200)}"
        } catch (t: Throwable) {
            "app read FAILED: exists=${file.exists()} ${t.javaClass.simpleName} ${t.message?.take(100)}"
        }
    }
}
