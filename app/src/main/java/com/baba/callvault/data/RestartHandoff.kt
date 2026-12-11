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
     * Carried beside [EXTRA_VIA]: [SystemClock.elapsedRealtime] when the route was started. That clock is system-wide (the old main
     * process, `:restart` and the new main process read the same value), monotonic (a clock correction cannot make a real arrival
     * look stale), and the backup alarm already runs on it. A reboot resets it, which can only make an old copy look stale, never fresh
     * (a recents relaunch does not keep intent extras across a reboot anyway). With it the route is a one-shot token that expires
     * ([MARKER_MAX_AGE_MS]).
     */
    const val EXTRA_AT = "restart_at"

    /** The route word [intent] carries, if it is one of ours, whatever its age; null otherwise. */
    fun routeOf(intent: Intent?): String? =
        runCatching { intent?.getStringExtra(EXTRA_VIA) }.getOrNull()?.takeIf { it == VIA_HANDOFF || it == VIA_ALARM }

    /**
     * The route [intent] brought the process up by, or null: none, unknown, or a token older than [MARKER_MAX_AGE_MS] at [now]
     * (a task-root intent the system keeps for a recents relaunch still holds its extras: that relaunch is not a restart, G17C-L7).
     * A route that is present but refused is told by the caller ([routeOf] is not null while this is).
     */
    fun freshVia(intent: Intent?, now: Long = android.os.SystemClock.elapsedRealtime()): String? {
        val via = runCatching { intent?.getStringExtra(EXTRA_VIA) }.getOrNull() ?: return null
        val at = runCatching { intent?.getLongExtra(EXTRA_AT, 0L) }.getOrNull() ?: 0L
        return via.takeIf { at > 0L && now - at in 0..MARKER_MAX_AGE_MS }
    }

    /**
     * One enum word in noBackupFilesDir, written by the `:restart` process when the hand-over did not end in a start (it may not
     * touch the logger or a database), read once, logged and deleted by the next main process that arrives by the alarm.
     */
    const val MARKER_FILE = "restart-handoff.outcome"

    /** A marker older than this is stale: it belongs to an earlier tap and is ignored and deleted. */
    const val MARKER_MAX_AGE_MS = 2 * 60_000L

    /** The marker holds the word and its write time: `WORD:epochMs`. */
    fun writeOutcome(context: Context, outcome: Outcome, now: Long = System.currentTimeMillis()) {
        runCatching { java.io.File(context.noBackupFilesDir, MARKER_FILE).writeText("${outcome.name}:$now") }
    }

    /**
     * The word the `:restart` process left, or null (none, unreadable, not one of ours, or older than [MARKER_MAX_AGE_MS] at [now]);
     * the file is removed either way.
     */
    fun takeOutcome(context: Context, now: Long = System.currentTimeMillis()): Outcome? {
        val file = java.io.File(context.noBackupFilesDir, MARKER_FILE)
        val text = runCatching { if (file.isFile && file.length() <= 64) file.readText().trim() else null }.getOrNull()
        runCatching { file.delete() }
        val word = text?.substringBefore(':')
        val at = text?.substringAfter(':', "")?.toLongOrNull() ?: return null
        if (now - at > MARKER_MAX_AGE_MS || at - now > MARKER_MAX_AGE_MS) return null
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
     * The hand-over as steps (G17-C r4c/e), so [RestartActivity] can poll from a main-thread Handler without ever blocking it:
     * [begin] ends the old process when [mayEnd]; each [poll] says whether it is gone yet and, once it is, starts MainActivity (a
     * fresh main process, which takes the backup alarm back when it arrives by [VIA_HANDOFF]). While the old process is still alive
     * after [WAIT_STEPS] looks, MainActivity is NOT started (it would run inside the old process) and the alarm stays armed. A start
     * that threw also leaves the alarm armed.
     */
    class Handover(
        private val intent: Intent,
        private val ownPid: Int,
        private val ownUid: Int,
        private val packageName: String,
        private val running: () -> List<Proc>?,
        private val end: (Int) -> Unit,
        private val startMain: (Intent) -> Unit,
    ) {
        private val oldPid = intent.getIntExtra(EXTRA_OLD_PID, -1)
        private var looks = 0

        /** NOT_OURS when the pid may not be ended (nothing was done); null once the old process has been ended. */
        fun begin(): Outcome? {
            if (!mayEnd(oldPid, ownPid, ownUid, packageName, runCatching(running).getOrNull())) return Outcome.NOT_OURS
            end(oldPid)
            return null
        }

        /** null = look again later; otherwise the end of the hand-over. */
        fun poll(): Outcome? {
            val list = runCatching(running).getOrNull()
            if (list != null && list.none { it.pid == oldPid }) {
                val main = Intent().setClassName(packageName, MAIN_ACTIVITY)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra(EXTRA_VIA, VIA_HANDOFF)
                    .putExtra(EXTRA_AT, android.os.SystemClock.elapsedRealtime())
                return if (runCatching { startMain(main) }.isSuccess) Outcome.STARTED else Outcome.START_FAILED
            }
            return if (++looks > WAIT_STEPS) Outcome.STILL_ALIVE else null
        }
    }

    /** The same steps run to the end with a blocking [pause] between looks (the tests; never on a main thread). */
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
        val handover = Handover(intent, ownPid, ownUid, packageName, running, end, startMain)
        handover.begin()?.let { return it }
        while (true) {
            handover.poll()?.let { return it }
            pause(WAIT_STEP_MS)
        }
    }

    /** The live process list of this uid's packages. */
    fun runningProcs(context: Context): List<Proc>? =
        context.getSystemService(ActivityManager::class.java)?.runningAppProcesses?.map {
            Proc(it.pid, it.uid, it.processName, it.pkgList?.toList().orEmpty())
        }

    fun endProcess(pid: Int) = Process.killProcess(pid)
}
