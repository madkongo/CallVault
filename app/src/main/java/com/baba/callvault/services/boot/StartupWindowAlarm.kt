/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines

/**
 * BabApps #538 round 2 (GP M2): a one-shot alarm at the start-up window's hard end. A process killed in the middle of the window, and not restarted,
 * would otherwise tell the user only at the keep-alive backup alarm's first step (20 minutes or more): the notice it held back is the only one that
 * outlives a dead process, so the window's own end must too. The alarm runs only [StartupNotices.judge]; a window that already ended makes it a no-op.
 * Armed when the window opens, cancelled when it closes. Allowed while idle (inexact: it never fires early, so the window is due when it does).
 */
internal object StartupWindowAlarm {
    /** After the hard cap, so the window is due when the alarm fires. */
    const val MARGIN_MS = 5_000L

    internal const val ACTION = "com.baba.callvault.action.STARTUP_WINDOW_END"
    private const val REQUEST_CODE = 538

    fun arm(context: Context, atElapsedMs: Long) {
        val app = context.applicationContext
        try {
            app.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsedMs, pendingIntent(app))
        } catch (e: Exception) {
            // Told, never silent: without it a killed process tells late (the backup alarm still judges).
            StartupWindow.say(app, SafeLine.of(SystemLines.SW_ALARM_NOT_SET, Arg.failure(e)))
        }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        runCatching { app.getSystemService(AlarmManager::class.java).cancel(pendingIntent(app)) }
    }

    private fun pendingIntent(app: Context): PendingIntent = PendingIntent.getBroadcast(
        app,
        REQUEST_CODE,
        Intent(app, StartupWindowAlarmReceiver::class.java).setAction(ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** The window-end alarm's broadcast (not exported): judges the window off the main thread, under `goAsync`. */
class StartupWindowAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != StartupWindowAlarm.ACTION) return
        val app = context.applicationContext ?: context
        val pending = goAsync()
        StartupNotices.launcher {
            try { runCatching { StartupNotices.judge(app) } } finally { pending?.finish() }
        }
    }
}
