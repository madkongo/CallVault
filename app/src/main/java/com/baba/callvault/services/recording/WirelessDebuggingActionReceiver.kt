/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.utils.AppLogger

/**
 * The "Turn Wireless debugging on" button on the paused-recording notification.
 *
 * CallVault leaves a Wireless-debugging switch the user turned off alone by default (2026-09-14). This is the
 * user asking for it back in one tap, so it runs as a user request — the only way past that respect.
 */
class WirelessDebuggingActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (intent.action == ACTION_KEEP_OFF) {
            // The user confirmed they turned it off: it stays theirs. Nothing is written. Their answer is the one thing that sets the wish.
            // The ledger write is a commit: off the main looper, with the broadcast held open until it is done. The question is taken down only after the answer
            // is stored, so a kill in between cannot leave ASKING with no question on screen.
            runOffMain(app, "cv-wd-answer") {
                com.baba.callvault.integrations.adb.WdLedger.of(app).setWish(com.baba.callvault.integrations.adb.UserWdWish.WANTS_OFF, com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.WdLines.WHY_ANSWERED_THEM))
                com.baba.callvault.system.health.SilentFailureNotifier.clearWirelessDebuggingQuestion(app)
                AppLogger.i(TAG, "User confirmed they turned Wireless debugging off; leaving it off")
                run { val line: com.baba.callvault.utils.safelog.SafeLine = com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.KeepAliveLines.WDAR_USER_CONFIRMED); runCatching { com.baba.callvault.integrations.adb.TransportTimeline.event(app, line) } }
            }
            return
        }
        if (intent.action != ACTION) return
        runOffMain(app, "cv-wd-action") {
            // "It was not me, turn it back on": the user had it on, so it is theirs and is never switched off by us (the wish, not ownership).
            com.baba.callvault.integrations.adb.WdLedger.of(app).setWish(com.baba.callvault.integrations.adb.UserWdWish.WANTS_ON, com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.WdLines.WHY_ANSWERED_TURN_ON))
            com.baba.callvault.system.health.SilentFailureNotifier.clearWirelessDebuggingQuestion(app)
            val on = AdbShell.asUserRequest { AdbShell.enableWirelessDebugging(app) }
            // The broadcast is finished as soon as the switch is written. The relaunch below can take the whole 24 s
            // launch budget, or queue behind another ADB user, and a receiver still pending that long is an ANR.
            // The keep-alive's foreground service keeps the process alive meanwhile.
            finishBroadcast()
            AppLogger.i(TAG, "User asked to turn Wireless debugging back on: ${if (on) "on" else "refused (see the log above)"}")
            if (on) {
                runCatching { RecorderBackend.ensureRunning(app) }
                    .onFailure { AppLogger.w(TAG, "Could not start the recorder after turning Wireless debugging on: ${it.message}") }
                // Refresh the notification now; left to the next keep-alive tick it went on saying
                // "keeps failing to start" for ~15 s while the recorder was already back.
                runCatching { DaemonKeepAliveService.start(app) }
            }
        }
    }

    private var pendingBroadcast: PendingResult? = null

    private fun finishBroadcast() {
        pendingBroadcast?.finish()
        pendingBroadcast = null
    }

    /** The one worker thread of this receiver: holds the broadcast open (null outside a real broadcast, as in a unit test) and always finishes it. */
    private fun runOffMain(app: Context, name: String, work: () -> Unit) {
        pendingBroadcast = goAsync()
        Thread {
            try { work() } catch (t: Throwable) {
                // Never an uncaught exception on this thread: said once, in words (no message), and the broadcast is still finished.
                AppLogger.w(TAG, "The Wireless debugging answer could not be applied: ${t.javaClass.simpleName}")
                run { val line: com.baba.callvault.utils.safelog.SafeLine = com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.KeepAliveLines.WDAR_ANSWER_NOT_STORED); runCatching { com.baba.callvault.integrations.adb.TransportTimeline.event(app, line) } }
            } finally { finishBroadcast() }
        }.apply { isDaemon = true; this.name = name }.start()
    }

    companion object {
        private const val TAG = "CV:WdAction"
        private const val ACTION = "com.baba.callvault.action.TURN_WIRELESS_DEBUGGING_ON"
        private const val ACTION_KEEP_OFF = "com.baba.callvault.action.KEEP_WIRELESS_DEBUGGING_OFF"

        /** "Yes, keep it off": answers the question without touching the switch. */
        fun keepOffPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, WirelessDebuggingActionReceiver::class.java).setAction(ACTION_KEEP_OFF),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, WirelessDebuggingActionReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
