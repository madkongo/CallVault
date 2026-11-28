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
import com.baba.callvault.MainActivity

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

    /**
     * What [RestartActivity] does: start MainActivity, cancel the backup alarm, then end the old process when [mayEnd]. A start that threw ends
     * nothing and leaves the alarm set (the app stays as it was). Returns true when the old process was ended.
     */
    fun run(
        intent: Intent,
        ownPid: Int,
        ownUid: Int,
        packageName: String,
        running: () -> List<Proc>?,
        startMain: (Intent) -> Unit,
        cancelBackup: () -> Unit,
        end: (Int) -> Unit,
    ): Boolean {
        val oldPid = intent.getIntExtra(EXTRA_OLD_PID, -1)
        val main = Intent().setClassName(packageName, MainActivity::class.java.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (runCatching { startMain(main) }.isFailure) return false
        // MainActivity is on its way: the backup alarm would only reopen it over the new process. Taken back before the old one ends.
        runCatching(cancelBackup)
        if (!mayEnd(oldPid, ownPid, ownUid, packageName, runCatching(running).getOrNull())) return false
        end(oldPid)
        return true
    }

    /** The live process list of this uid's packages. */
    fun runningProcs(context: Context): List<Proc>? =
        context.getSystemService(ActivityManager::class.java)?.runningAppProcesses?.map {
            Proc(it.pid, it.uid, it.processName, it.pkgList?.toList().orEmpty())
        }

    fun endProcess(pid: Int) = Process.killProcess(pid)
}
