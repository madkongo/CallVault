/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Process

/**
 * The hand-over of "Restart now" (G17-C r4, review G17C-R3-M1). On Android 14+ an alarm that fires 1.5 s later, after the app is
 * gone, may not be let start MainActivity. So the tap, while the app is still visible, starts [RestartActivity] in the `:restart`
 * process; that one starts MainActivity (it is visible, so allowed) and only then ends the old process. The alarm stays as the backup.
 *
 * The `:restart` process touches no database, no preferences and no Room, and CallVaultApplication starts nothing in it.
 */
object RestartHandoff {

    const val PROCESS_SUFFIX = ":restart"
    const val EXTRA_OLD_PID = "old_pid"

    /** Carried by the intent that opens MainActivity: which route brought the new process up (G17-C r4d, always-on diagnosis). */
    const val EXTRA_VIA = "restart_via"
    const val VIA_HANDOFF = "HANDOFF"
    const val VIA_ALARM = "ALARM"

    /**
     * One enum word in noBackupFilesDir, written by the `:restart` process when the hand-over did not end in a start (it may not
     * touch the logger or a database), read once, logged and deleted by the next main process that arrives by the alarm.
     */
    const val MARKER_FILE = "restart-handoff.outcome"

    fun writeOutcome(context: Context, outcome: Outcome) {
        runCatching { java.io.File(context.noBackupFilesDir, MARKER_FILE).writeText(outcome.name) }
    }

    /** The word the `:restart` process left, or null (none, unreadable, or not one of ours); the file is removed either way. */
    fun takeOutcome(context: Context): Outcome? {
        val file = java.io.File(context.noBackupFilesDir, MARKER_FILE)
        val word = runCatching { if (file.isFile && file.length() <= 64) file.readText().trim() else null }.getOrNull()
        runCatching { file.delete() }
        return Outcome.entries.firstOrNull { it.name == word }
    }

    /** One running process, as ActivityManager lists it. */
    data class Proc(val pid: Int, val uid: Int, val processName: String, val packages: List<String>)

    fun isRestartProcess(processName: String?): Boolean = processName?.endsWith(PROCESS_SUFFIX) == true

    /** The intent that starts [RestartActivity] from the visible app; it carries the pid to end. */
    fun handoffIntent(context: Context, oldPid: Int): Intent =
        Intent(context, RestartActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            .putExtra(EXTRA_OLD_PID, oldPid)

    /**
     * Pure: may [pid] be ended? Only a live process of THIS package and uid, named exactly as the package (the main process), and
     * not the caller. An unreadable process list is a no.
     */
    fun mayEnd(pid: Int, ownPid: Int, ownUid: Int, packageName: String, running: List<Proc>?): Boolean {
        if (pid <= 0 || pid == ownPid || running == null) return false
        val proc = running.firstOrNull { it.pid == pid } ?: return false
        return proc.uid == ownUid && proc.processName == packageName && packageName in proc.packages
    }

    /** What the hand-over did. [UNKNOWN] is only a log word (the restart process left none). Only [STARTED] means a fresh main process was asked for; every other word leaves the app as it was. */
    enum class Outcome { STARTED, NOT_OURS, STILL_ALIVE, START_FAILED, UNKNOWN }

    /** The bounded wait for the old process to be gone: [WAIT_STEPS] looks, [WAIT_STEP_MS] apart (3 s at most). */
    const val WAIT_STEPS = 30
    const val WAIT_STEP_MS = 100L

    /** MainActivity's class name; a string so the `:restart` process never loads the class. A test ties it to the real class. */
    const val MAIN_ACTIVITY = "com.baba.callvault.MainActivity"

    /**
     * What [RestartActivity] does (G17-C r4c): end the old process when [mayEnd], wait a bounded time until it is gone, and only
     * then start MainActivity, which makes a fresh main process (that process takes the backup alarm back,
     * [RestoreRestart.atProcessStart]). While the old process is still alive after the bound, MainActivity is NOT started (it would run
     * inside the old process) and the alarm stays armed as the net. A start that threw also leaves the alarm armed.
     */
    fun run(
        intent: Intent,
        ownPid: Int,
        ownUid: Int,
        packageName: String,
        running: () -> List<Proc>?,
        end: (Int) -> Unit,
        pause: (Long) -> Unit,
        startMain: (Intent) -> Unit,
    ): Outcome {
        val oldPid = intent.getIntExtra(EXTRA_OLD_PID, -1)
        if (!mayEnd(oldPid, ownPid, ownUid, packageName, runCatching(running).getOrNull())) return Outcome.NOT_OURS
        end(oldPid)
        var gone = false
        for (step in 0 until WAIT_STEPS) {
            val list = runCatching(running).getOrNull()
            if (list != null && list.none { it.pid == oldPid }) { gone = true; break }
            pause(WAIT_STEP_MS)
        }
        if (!gone) return Outcome.STILL_ALIVE
        val main = Intent().setClassName(packageName, MAIN_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(EXTRA_VIA, VIA_HANDOFF)
        return if (runCatching { startMain(main) }.isSuccess) Outcome.STARTED else Outcome.START_FAILED
    }

    /** The live process list of this uid's packages. */
    fun runningProcs(context: Context): List<Proc>? =
        context.getSystemService(ActivityManager::class.java)?.runningAppProcesses?.map {
            Proc(it.pid, it.uid, it.processName, it.pkgList?.toList().orEmpty())
        }

    fun endProcess(pid: Int) = Process.killProcess(pid)
}
