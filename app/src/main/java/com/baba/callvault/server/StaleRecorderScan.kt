/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import java.io.File

/**
 * The recorder's "clear every other CallVault recorder process" step (G06-A, BabApps #436, #214), in-process.
 *
 * It replaces two forked `pgrep -f` runs whose output was read to EOF before the 5 s wait, so nothing bounded them. It
 * walks `/proc/<pid>/cmdline` itself. It sees what `pgrep` saw because it runs in the same recorder process: the same uid
 * (2000 for our daemon and a non-root Shizuku, 0 for root Shizuku or Sui), the same groups and the same SELinux domain,
 * and `pgrep` read the very same files.
 *
 * - **Which processes:** a command line holding our daemon's class, or a process named `com.baba.callvault…:recorder`
 *   (our Shizuku-hosted recorder, any build suffix). Another app's `:recorder` is NOT ours and is never a target (the old
 *   `pgrep -f :recorder` matched it). Then [RecorderProcessFilter] drops the adb launcher shell and a `--selfcheck` process.
 * - **Bounded:** the walk runs under [BoundedCall] with [SCAN_CAP_MS]. A walk that times out, is busy or throws is
 *   UNKNOWN and kills nothing.
 * - **Unreadable entries** (the process ended mid-walk, or the read was refused) are skipped and counted, with one line
 *   per walk.
 * - **Only recorder uids:** a process is a target only under uid 2000 (shell) or 0 (root Shizuku or Sui).
 * - **Re-verified before each kill (G06-A r2):** right before the kill, its command line, start time and uid are read
 *   again. Any change (the pid was reused) or a failed read means no kill, logged.
 * - **A failed kill** (EPERM: a uid-2000 host cannot kill a root host) is logged and counted, never taken as cleared.
 * - [last] answers `diagnosticDump(`[DUMP_KEY]`)`: `v1;cleared=<n>;failed=<n>;unreadable=<n>`, `none` before the first
 *   walk, or `unknown:<why>`. `unreadable` counts the entries the walk or the re-verify could not read, so a blind walk
 *   is never mistaken for a clean one (r2 M-1).
 */
internal class StaleRecorderScan(
    private val myPid: Int,
    private val kill: (Int) -> Unit,
    private val log: (String) -> Unit,
    private val warn: (String) -> Unit,
    private val procRoot: File = File("/proc"),
    private val capMs: Long = SCAN_CAP_MS,
    private val betweenWalkAndKillsForTest: () -> Unit = {},
) {

    /** One of our processes as the walk saw it: what the kill re-checks. */
    data class Seen(val pid: Int, val cmdline: String, val startTicks: String, val uid: Int, val description: String)

    /** One walk's findings. */
    data class Found(
        val victims: List<Seen>,
        val launchers: List<Seen>,
        val foreignUid: List<Seen>,
        val unreadable: Int,
        val myParent: String,
    )

    /** What the last clear did, as [DUMP_KEY] answers it. */
    @Volatile
    var last: String = "none"
        private set

    /** Walks, then kills the victims on this thread. Returns the [DUMP_KEY] answer, also kept in [last]. */
    fun clear(): String {
        val answer = when (val r = BoundedCall.run(SCAN_NAME, capMs, log = warn) { walk() }) {
            is BoundedResult.Done -> killAll(r.value)
            BoundedResult.TimedOut -> unknown("timeout", "timed out after $capMs ms")
            BoundedResult.Busy -> unknown("busy", "found an earlier scan still running")
            is BoundedResult.Threw -> unknown("threw", "threw ${r.error.javaClass.simpleName}")
            BoundedResult.NoValue -> unknown("none", "gave no result")
        }
        last = answer
        return answer
    }

    private fun unknown(code: String, why: String): String {
        warn("Not clearing other recorder processes: the scan $why, so nothing is known and nothing is killed")
        return "unknown:$code"
    }

    private fun killAll(found: Found): String {
        if (found.unreadable > 0) log("Skipped ${found.unreadable} /proc entr(ies) that could not be read (ended mid-scan or refused)")
        if (found.launchers.isNotEmpty()) {
            log("Not clearing ${found.launchers.size} launcher process(es) that only mention the recorder: ${found.launchers.map { it.description }} (I am $myPid)")
        }
        if (found.foreignUid.isNotEmpty()) {
            log("Not clearing ${found.foreignUid.size} process(es) under a uid no recorder runs as: ${found.foreignUid.map { "${it.description} uid=${it.uid}" }}")
        }
        var unreadable = found.unreadable
        if (found.victims.isEmpty()) {
            log("No other recorder processes to clear")
            return answer(0, 0, unreadable)
        }
        log("Clearing ${found.victims.size} other recorder process(es): ${found.victims.map { it.description }} (I am $myPid, parent ${found.myParent})")
        betweenWalkAndKillsForTest()
        var cleared = 0
        var failed = 0
        for (seen in found.victims) {
            when (stillTheSame(seen)) {
                null -> {
                    unreadable++
                    warn("Not killing ${seen.pid}: it could not be read again before the kill (it may have ended)")
                    continue
                }
                false -> {
                    warn("Not killing ${seen.pid}: it changed since the scan (command line, start time or uid), so the pid was reused")
                    continue
                }
                true -> Unit
            }
            try {
                kill(seen.pid)
                cleared++
            } catch (t: Throwable) {
                failed++
                warn("Could not kill ${seen.pid}: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        return answer(cleared, failed, unreadable)
    }

    private fun answer(cleared: Int, failed: Int, unreadable: Int) = "v1;cleared=$cleared;failed=$failed;unreadable=$unreadable"

    /** True when [seen.pid] is still the process the walk saw; false when it changed; null when it could not be read. */
    private fun stillTheSame(seen: Seen): Boolean? {
        val cmdline = readCmdline(seen.pid) ?: return null
        val start = statFields(seen.pid)?.getOrNull(START_FIELD) ?: return null
        val uid = readUid(seen.pid) ?: return null
        return cmdline == seen.cmdline && start == seen.startTicks && uid == seen.uid
    }

    /** The walk itself: pure reads of [procRoot]. */
    internal fun walk(): Found {
        val pids = procRoot.list()?.mapNotNull { it.toIntOrNull() } ?: error("cannot list $procRoot")
        val victims = ArrayList<Seen>()
        val launchers = ArrayList<Seen>()
        val foreign = ArrayList<Seen>()
        var unreadable = 0
        for (pid in pids) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("scan given up")
            if (pid == myPid) continue
            val cmdline = readCmdline(pid)
            if (cmdline == null) {
                unreadable++
                continue
            }
            if (!isOurs(cmdline)) continue
            // Ours by its command line: what the kill must find unchanged. An unreadable start time or uid is unknown.
            val fields = statFields(pid)
            val start = fields?.getOrNull(START_FIELD)
            val uid = readUid(pid)
            if (start == null || uid == null) {
                unreadable++
                continue
            }
            val seen = Seen(pid, cmdline, start, uid, describe(pid, cmdline, fields))
            when {
                uid !in RECORDER_UIDS -> foreign += seen
                RecorderProcessFilter.isRecorderHost(cmdline) -> victims += seen
                else -> launchers += seen
            }
        }
        return Found(victims, launchers, foreign, unreadable, statFields(myPid)?.getOrNull(1) ?: "?")
    }

    private fun readCmdline(pid: Int): String? = try {
        File(procRoot, "$pid/cmdline").readText()
    } catch (_: Exception) {
        null
    }

    /** The real uid from `/proc/<pid>/status` (`Uid:` real effective saved fs), or null when it cannot be read. */
    private fun readUid(pid: Int): Int? = runCatching {
        File(procRoot, "$pid/status").readLines().firstOrNull { it.startsWith("Uid:") }
            ?.removePrefix("Uid:")?.split(' ', '\t')?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()
    }.getOrNull()

    /** `/proc/<pid>/stat` fields after the ")" of the name: [0]=state, [1]=ppid, ... [19]=starttime (clock ticks). */
    private fun statFields(pid: Int): List<String>? = runCatching {
        File(procRoot, "$pid/stat").readText().substringAfterLast(')').trim().split(' ')
    }.getOrNull()

    /** `pid=123 ppid=45 start=<ticks since boot> argv=app_process / …` for the log. */
    private fun describe(pid: Int, cmdline: String, f: List<String>?): String {
        val argv = cmdline.replace('\u0000', ' ').trim().take(120)
        return "pid=$pid ppid=${f?.getOrNull(1) ?: "?"} start=${f?.getOrNull(START_FIELD) ?: "?"} argv=$argv"
    }

    companion object {
        const val DUMP_KEY = "stale_clear_last"
        const val SCAN_CAP_MS = 1_500L

        /** The start time's index in [statFields] (field 22 of `/proc/<pid>/stat`, clock ticks since boot). */
        private const val START_FIELD = 19

        /** The uids a CallVault recorder runs as: shell (our daemon, non-root Shizuku) and root (root Shizuku, Sui). */
        private val RECORDER_UIDS = setOf(2000, 0)
        private const val SCAN_NAME = "cv-stale-scan"
        private const val DAEMON_CLASS = "com.baba.callvault.server.RecorderServer"
        private const val PACKAGE_PREFIX = "com.baba.callvault"

        /**
         * One of OUR recorder processes by its command line (NUL-separated): our daemon's class anywhere on it (as
         * `pgrep -f` matched), or a process named `com.baba.callvault…:recorder`. Another app's `:recorder` is not.
         */
        fun isOurs(cmdline: String): Boolean {
            if (cmdline.isEmpty()) return false
            if (cmdline.replace('\u0000', ' ').contains(DAEMON_CLASS)) return true
            val argv0 = cmdline.substringBefore('\u0000').trim()
            return argv0.startsWith(PACKAGE_PREFIX) && argv0.endsWith(":recorder")
        }
    }
}
