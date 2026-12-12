/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.services.recording.CauseHint
import com.baba.callvault.services.recording.DownSource
import com.baba.callvault.services.recording.ShizukuDownDiagnosis
import com.baba.callvault.utils.AppLogger
import android.os.SystemClock
import rikka.shizuku.Shizuku

/**
 * Notices, while CallVault runs, that Shizuku has stopped — and helps it be started again.
 *
 * Measured on the OP9 on 2026-09-14 (S3 in docs/dev-notes/2026-09-14-debugging-switches-model.md): with
 * CallVault in Shizuku mode, turning USB debugging off stopped adbd, Shizuku's server with it, and CallVault's
 * recorder. The home screen said "Shizuku is not ready" — and nothing else did. The "cannot record" warning
 * only posted from the boot path, and nothing listened for Shizuku's binder dying, so a user who did not
 * open the app would learn it from a missed call.
 *
 * The second half: after USB debugging goes off, Wireless debugging still reads on while adbd is stopped, so
 * Shizuku's own "Start via Wireless debugging" has nothing to connect to. Switching it off and on starts adbd
 * again (✅ OP9). That cycle ends with the switch as the user left it, so it is allowed in Shizuku mode; turning
 * the switch on from off is not.
 */
object ShizukuLifecycleWatcher {

    private const val TAG = "CV:ShizukuWatch"

    @Volatile private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        runCatching {
            Shizuku.addBinderDeadListener { onDead(app) }
            // Sticky: if Shizuku is already up when this installs, clear any warning left from before.
            Shizuku.addBinderReceivedListenerSticky { onReceived(app) }
        }.onFailure { AppLogger.w(TAG, "Could not watch Shizuku: ${it.message}") }
    }

    private fun inShizukuMode(context: Context) =
        runCatching { AppPreferences(context).getPrivilegedMode().needsShizuku }.getOrDefault(false)

    private fun onDead(context: Context) {
        // In every mode: a stale binding would block the next bind whichever mode the user is in by then.
        ShizukuBackend.onShizukuDied()
        if (!inShizukuMode(context)) return
        AppLogger.w(TAG, "Shizuku stopped; calls will not be recorded until it is started again")
        // The binder-death event is positive and newer than any read: Shizuku's server is gone now (design W3-G07 §3.2).
        ShizukuStatusCache.record(ShizukuStatus.NOT_RUNNING, SystemClock.elapsedRealtime())
        // Shizuku's own death takes our recorder with it: never counted as the phone killing the recorder (r2 L5).
        ShizukuRecorderHealth.onShizukuDied(SystemClock.elapsedRealtime())
        Thread {
            runCatching { SilentFailureNotifier.warnRecorderDownNow(context, DownSource.SHIZUKU_DIED, CauseHint.SHIZUKU_DIED) }
                .onFailure { AppLogger.w(TAG, "Could not post the Shizuku-stopped alert: ${it.javaClass.simpleName}") }
            runCatching { ShizukuDownDiagnosis.logCause(context, hint = CauseHint.SHIZUKU_DIED) }
            runCatching { AdbShell.reviveAdbdIfStopped(context, "Shizuku stopped", mayEnable = false) }
                .onFailure { AppLogger.w(TAG, "Could not check adbd after Shizuku stopped: ${it.message}") }
        }.apply { isDaemon = true; name = "cv-shizuku-dead" }.start()
    }

    private fun onReceived(context: Context) {
        if (!inShizukuMode(context)) return
        AppLogger.i(TAG, "Shizuku is running")
        // Not cleared yet: Shizuku being up says nothing about our recorder having bound. The warning goes only when a
        // recorder is actually there, and stays (or returns) when it is not (C68).
        Thread {
            val up = runCatching { RecorderBackend.ensureRunning(context) }
                .onFailure { AppLogger.w(TAG, "Could not start the recorder after Shizuku returned: ${it.message}") }
                .getOrDefault(false)
            // Read after the attempt, on this thread: the freshest status for the cause (the bind outcome is already counted).
            val takenAt = SystemClock.elapsedRealtime() // dated before the read (G07-B r2 L4)
            runCatching { ShizukuStatusRead.statusFresh(context) }.getOrNull()
                ?.takeIf { it != ShizukuStatus.NOT_ANSWERING } // unknown names no cause
                ?.let { ShizukuStatusCache.record(it, takenAt) }
            if (up) {
                SilentFailureNotifier.clearRecorderUnavailable(context)
                com.baba.callvault.services.boot.StartupNotices.onRecorderReady(context, com.baba.callvault.services.boot.StartupNotices.ReadySource.SHIZUKU_BOUND)
            } else {
                AppLogger.w(TAG, "Shizuku is running but no recorder bound; the warning stays")
                SilentFailureNotifier.warnRecorderDownNow(context, DownSource.SHIZUKU_NO_BIND)
            }
            runCatching { ShizukuDownDiagnosis.logCause(context) }
        }.apply { isDaemon = true; name = "cv-shizuku-back" }.start()
    }
}
