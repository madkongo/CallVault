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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.utils.safelog.ListSep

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
 *   again. Any change or a failed read means no kill, told in one line per scan ("pid changed or unreadable").
 * - **All of it is bounded (r3):** the walk, the re-checks and the kills run on one worker under [BoundedCall]. When the
 *   bound passes, nothing more is killed, and the answer is `unknown:<why>`, with the counts of any kills made before.
 * - **A failed kill** (EPERM: a uid-2000 host cannot kill a root host) is logged and counted, never taken as cleared.
 * - [last] answers `diagnosticDump(`[DUMP_KEY]`)`: `v1;cleared=<n>;failed=<n>;unreadable=<n>`, `none` before the first
 *   walk, or `unknown:<why>`. `unreadable` counts the entries the walk or the re-verify could not read, so a blind walk
 *   is never mistaken for a clean one (r2 M-1).
 */
internal class StaleRecorderScan(
    private val myPid: Int,
    private val kill: (Int) -> Unit,
    private val log: (SafeLine) -> Unit,
    private val warn: (SafeLine) -> Unit,
    private val procRoot: File = File("/proc"),
    private val capMs: Long = SCAN_CAP_MS,
    private val betweenWalkAndKillsForTest: () -> Unit = {},
    private val readText: (File) -> String = { it.readText() },
) {

    /** One of our processes as the walk saw it: what the kill re-checks. */
    data class Seen(val pid: Int, val cmdline: String, val startTicks: String, val uid: Int, val description: SafeLine)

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

    /**
     * The kills made so far, shared between the bounded worker and the caller. A kill and its count are one step under
     * [lock], and the caller's give-up takes the same lock: once it has given up, the worker kills nothing more, and the
     * counts the caller reads are exactly the kills that happened (G06-A r3).
     */
    private class Progress {
        private val lock = Any()
        private var gaveUp = false
        var cleared = 0
            private set
        var failed = 0
            private set
        var unreadable = 0
            private set

        /** Runs [kill] and counts it, unless the caller already gave up. False when it gave up (nothing was run). */
        fun killIfGoing(kill: () -> Boolean): Boolean = synchronized(lock) {
            if (gaveUp) return false
            if (kill()) cleared++ else failed++
            true
        }

        fun addUnreadable(n: Int) = synchronized(lock) { unreadable += n }

        /** Gives up and returns the counts as they stand: no kill can follow. */
        fun giveUp(): Triple<Int, Int, Int> = synchronized(lock) { gaveUp = true; Triple(cleared, failed, unreadable) }

        val isGivenUp: Boolean get() = synchronized(lock) { gaveUp }
    }

    /**
     * Walks, re-checks and kills, all on one bounded worker ([capMs]), so a /proc read that parks can never hold the
     * caller (the recorder's binder thread). Returns the [DUMP_KEY] answer, also kept in [last].
     */
    fun clear(): String {
        val progress = Progress()
        val r = BoundedCall.run(BoundedName.STALE_SCAN, capMs, log = warn, onTimeout = { progress.giveUp() }) { walkAndKill(progress) }
        val answer = when (r) {
            is BoundedResult.Done -> r.value
            BoundedResult.TimedOut -> unknown("timeout", SafeLine.of(RecorderLines.RS_SRS_TIMED_OUT, Arg.ms(capMs)), progress)
            BoundedResult.Busy -> unknown("busy", SafeLine.of(RecorderLines.RS_SRS_BUSY), progress)
            is BoundedResult.Threw -> unknown("threw", SafeLine.of(RecorderLines.RS_SRS_THREW, Arg.cls(r.error)), progress)
            BoundedResult.NoValue -> unknown("none", SafeLine.of(RecorderLines.RS_SRS_NO_RESULT), progress)
        }
        last = answer
        return answer
    }

    private fun unknown(code: String, why: SafeLine, progress: Progress): String {
        val (cleared, failed, unreadable) = progress.giveUp()
        warn(
            if (cleared + failed > 0) SafeLine.of(RecorderLines.RS_SRS_UNKNOWN_SOME, Arg.line(why), Arg.count(cleared), Arg.count(failed))
            else SafeLine.of(RecorderLines.RS_SRS_UNKNOWN_NONE, Arg.line(why)),
        )
        return if (cleared + failed + unreadable == 0) "unknown:$code" else "unknown:$code;cleared=$cleared;failed=$failed;unreadable=$unreadable"
    }

    private fun walkAndKill(progress: Progress): String {
        val found = walk()
        progress.addUnreadable(found.unreadable)
        if (found.unreadable > 0) log(SafeLine.of(RecorderLines.RS_SRS_SKIPPED, Arg.count(found.unreadable)))
        if (found.launchers.isNotEmpty()) {
            log(SafeLine.of(RecorderLines.RS_SRS_LAUNCHERS, Arg.count(found.launchers.size), Arg.list(found.launchers.map { Arg.line(it.description) }, ListSep.COMMA), Arg.pid(myPid)))
        }
        if (found.foreignUid.isNotEmpty()) {
            log(SafeLine.of(RecorderLines.RS_SRS_FOREIGN, Arg.count(found.foreignUid.size), Arg.list(found.foreignUid.map { Arg.line(SafeLine.of(RecorderLines.RS_SRS_WITH_UID, Arg.line(it.description), Arg.uid(it.uid))) }, ListSep.COMMA)))
        }
        if (found.victims.isEmpty()) {
            log(SafeLine.of(RecorderLines.RS_SRS_NONE))
            return answer(progress)
        }
        log(SafeLine.of(RecorderLines.RS_SRS_CLEARING, Arg.count(found.victims.size), Arg.list(found.victims.map { Arg.line(it.description) }, ListSep.COMMA), Arg.pid(myPid), found.myParent.toIntOrNull()?.let { Arg.pid(it) } ?: Arg.line(SafeLine.of(RecorderLines.RS_UNKNOWN_Q))))
        betweenWalkAndKillsForTest()
        val changed = ArrayList<Int>()
        for (seen in found.victims) {
            if (Thread.currentThread().isInterrupted || progress.isGivenUp) break
            when (stillTheSame(seen)) {
                null -> { progress.addUnreadable(1); changed += seen.pid; continue }
                false -> { changed += seen.pid; continue }
                true -> Unit
            }
            val going = progress.killIfGoing {
                try {
                    kill(seen.pid)
                    true
                } catch (t: Throwable) {
                    warn(SafeLine.of(RecorderLines.RS_SRS_KILL_FAILED, Arg.pid(seen.pid), Arg.failure(t)))
                    false
                }
            }
            if (!going) break
        }
        // One line per scan, never per entry (r3).
        if (changed.isNotEmpty()) warn(SafeLine.of(RecorderLines.RS_SRS_CHANGED, Arg.count(changed.size), Arg.list(changed.map { Arg.pid(it) }, ListSep.COMMA)))
        return answer(progress)
    }

    private fun answer(progress: Progress) = "v1;cleared=${progress.cleared};failed=${progress.failed};unreadable=${progress.unreadable}"

    /** True when [seen.pid] is still the process the walk saw; false when it changed; null when it could not be read. */
    private fun stillTheSame(seen: Seen): Boolean? {
        val cmdline = readCmdline(seen.pid) ?: return null
        val start = statFields(seen.pid)?.getOrNull(START_FIELD) ?: return null
        val uid = readUid(seen.pid) ?: return null
        return cmdline == seen.cmdline && start == seen.startTicks && uid == seen.uid
    }

    /** The walk itself: pure reads of [procRoot]. */
    internal fun walk(): Found {
        val pids = procRoot.list()?.mapNotNull { it.toIntOrNull() }?.sorted() ?: error("cannot list $procRoot")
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
        readText(File(procRoot, "$pid/cmdline"))
    } catch (_: Exception) {
        null
    }

    /** The real uid from `/proc/<pid>/status` (`Uid:` real effective saved fs), or null when it cannot be read. */
    private fun readUid(pid: Int): Int? = runCatching {
        readText(File(procRoot, "$pid/status")).lines().firstOrNull { it.startsWith("Uid:") }
            ?.removePrefix("Uid:")?.split(' ', '\t')?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()
    }.getOrNull()

    /** `/proc/<pid>/stat` fields after the ")" of the name: [0]=state, [1]=ppid, ... [19]=starttime (clock ticks). */
    private fun statFields(pid: Int): List<String>? = runCatching {
        readText(File(procRoot, "$pid/stat")).substringAfterLast(')').trim().split(' ')
    }.getOrNull()

    /** `pid=123 ppid=45 start=<ticks since boot> argv=app_process / …` for the log. */
    private fun describe(pid: Int, cmdline: String, f: List<String>?): SafeLine {
        val argv = cmdline.replace('\u0000', ' ').trim().take(120)
        val question = Arg.line(SafeLine.of(RecorderLines.RS_UNKNOWN_Q))
        return SafeLine.of(
            RecorderLines.RS_SRS_DESC, Arg.pid(pid),
            f?.getOrNull(1)?.toIntOrNull()?.let { Arg.pid(it) } ?: question,
            f?.getOrNull(START_FIELD)?.toLongOrNull()?.let { Arg.seconds(it / CLOCK_TICKS_PER_SECOND) } ?: question,
            Arg.process(argv, null),
        )
    }

    companion object {
        const val DUMP_KEY = "stale_clear_last"

        /** `/proc/<pid>/stat` counts in clock ticks (USER_HZ, 100 on Android); the line says seconds so a long uptime stays under the number cap. */
        private const val CLOCK_TICKS_PER_SECOND = 100L
        const val SCAN_CAP_MS = 1_500L

        /** The start time's index in [statFields] (field 22 of `/proc/<pid>/stat`, clock ticks since boot). */
        private const val START_FIELD = 19

        /** The uids a CallVault recorder runs as: shell (our daemon, non-root Shizuku) and root (root Shizuku, Sui). */
        private val RECORDER_UIDS = setOf(2000, 0)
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
