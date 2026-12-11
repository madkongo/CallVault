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
import com.baba.callvault.BuildConfig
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
 * - **Which processes (W3-G13 §4.1, N2-045):** a process is looked at when its command line holds our daemon's class, or it
 *   is named `com.baba.callvault…:recorder`; it is KILLED only when [RecorderProcessFilter.classify] says OURS for this
 *   build's application id: argv0 exactly `<appId>:recorder`, or `app_process` running the daemon class from an install
 *   directory named `<appId>-…`. Another build's recorder (`.instrtest`), another app's `:recorder`, the adb launcher shell and
 *   a `--selfcheck` process are left alone (the former counted as `others`). An unreadable command line is skipped and counted.
 * - **Scrcpy servers (§4.2):** only [clearScrcpy] looks at them, never [clear]. A `com.genymobile.scrcpy.Server` process is killed only when its own `CLASSPATH`
 *   ([OwnScrcpyServer]) names a jar CallVault put there. An environment that cannot be read is NOT killed and is counted
 *   as unreadable (a root-owned orphan seen by a shell host: the root host kills its own).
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
    /** The application id this build answers for: what "ours" means (W3-G13 §4.1). */
    private val appId: String = BuildConfig.APPLICATION_ID,
) {

    /**
     * What one scan covers: [ALL] is our recorder hosts only (a host start's clear), [SCRCPY_ONLY] is our scrcpy servers only
     * (the start and stop of a scrcpy capture). A host's clear never touches a scrcpy server: one may be a live child of a host
     * that is mid-call on the scrcpy fallback (G13-D1 r1).
     */
    private enum class Scope { ALL, SCRCPY_ONLY }

    /** One of our processes as the walk saw it: what the kill re-checks. */
    data class Seen(
        val pid: Int,
        val cmdline: String,
        val startTicks: String,
        val uid: Int,
        val description: SafeLine,
        /** A scrcpy server's own `CLASSPATH` as the walk read it: the kill re-reads it. Null for a recorder host. */
        val classpath: String? = null,
    )

    /** One walk's findings. */
    data class Found(
        val victims: List<Seen>,
        val launchers: List<Seen>,
        val foreignUid: List<Seen>,
        val others: List<Seen>,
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
        var others = 0
            private set

        /** Runs [kill] and counts it, unless the caller already gave up. False when it gave up (nothing was run). */
        fun killIfGoing(kill: () -> Boolean): Boolean = synchronized(lock) {
            if (gaveUp) return false
            if (kill()) cleared++ else failed++
            true
        }

        fun addUnreadable(n: Int) = synchronized(lock) { unreadable += n }

        fun addOthers(n: Int) = synchronized(lock) { others += n }

        /** Gives up and returns the counts as they stand: no kill can follow. */
        fun giveUp(): Triple<Int, Int, Int> = synchronized(lock) { gaveUp = true; Triple(cleared, failed, unreadable) }

        val isGivenUp: Boolean get() = synchronized(lock) { gaveUp }
    }

    /**
     * Walks, re-checks and kills, all on one bounded worker ([capMs]), so a /proc read that parks can never hold the
     * caller (the recorder's binder thread). Returns the [DUMP_KEY] answer, also kept in [last].
     */
    fun clear(): String = run(Scope.ALL).also { last = it }

    /**
     * Ends only OUR leftover scrcpy servers, under the same bound and the same re-check before each kill (W3-G13 §4.2). Run at the
     * start and stop of a scrcpy capture, where the old code ended every scrcpy server by name. Does not touch [last].
     */
    fun clearScrcpy(): String = run(Scope.SCRCPY_ONLY)

    /**
     * READ-ONLY (G04-D2 §2.10 stay rule): how many OTHER recorder hosts of ours are running now, self excluded, or null when that is
     * unknown (a walk that timed out, threw, or could not read an entry). Never kills, never touches [last].
     */
    fun otherHostCountOrNull(): Int? {
        val r = BoundedCall.run(BoundedName.STALE_SCAN, capMs, log = warn) { walk(Scope.ALL) }
        val found = (r as? BoundedResult.Done)?.value ?: return null
        return if (found.unreadable > 0) null else found.victims.size
    }

    private fun run(scope: Scope): String {
        val progress = Progress()
        val r = BoundedCall.run(BoundedName.STALE_SCAN, capMs, log = warn, onTimeout = { progress.giveUp() }) { walkAndKill(progress, scope) }
        val answer = when (r) {
            is BoundedResult.Done -> r.value
            BoundedResult.TimedOut -> unknown("timeout", SafeLine.of(RecorderLines.RS_SRS_TIMED_OUT, Arg.ms(capMs)), progress)
            BoundedResult.Busy -> unknown("busy", SafeLine.of(RecorderLines.RS_SRS_BUSY), progress)
            is BoundedResult.Threw -> unknown("threw", SafeLine.of(RecorderLines.RS_SRS_THREW, Arg.cls(r.error)), progress)
            BoundedResult.NoValue -> unknown("none", SafeLine.of(RecorderLines.RS_SRS_NO_RESULT), progress)
        }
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

    private fun walkAndKill(progress: Progress, scope: Scope): String {
        val found = walk(scope)
        progress.addUnreadable(found.unreadable)
        progress.addOthers(found.others.size)
        if (found.others.isNotEmpty()) {
            log(SafeLine.of(RecorderLines.RS_SRS_OTHERS, Arg.count(found.others.size), Arg.list(found.others.map { Arg.line(it.description) }, ListSep.COMMA)))
        }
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

    /** `others` (processes left alone because they are not ours) is added only when there were some, so a clean answer reads as before. */
    private fun answer(progress: Progress) =
        "v1;cleared=${progress.cleared};failed=${progress.failed};unreadable=${progress.unreadable}" +
            if (progress.others > 0) ";others=${progress.others}" else ""

    /** True when [seen.pid] is still the process the walk saw; false when it changed; null when it could not be read. */
    private fun stillTheSame(seen: Seen): Boolean? {
        val cmdline = readCmdline(seen.pid) ?: return null
        val start = statFields(seen.pid)?.getOrNull(START_FIELD) ?: return null
        val uid = readUid(seen.pid) ?: return null
        // A scrcpy server is ours by its CLASSPATH: read again right before the kill, and it must be the same and still ours.
        if (seen.classpath != null) {
            val classpath = readEnviron(seen.pid)?.let { OwnScrcpyServer.classpathOf(it) } ?: return null
            if (classpath != seen.classpath || !OwnScrcpyServer.isOurs(classpath, appId)) return false
        }
        return cmdline == seen.cmdline && start == seen.startTicks && uid == seen.uid
    }

    /** The walk itself: pure reads of [procRoot]. */
    internal fun walk(): Found = walk(Scope.ALL)

    private fun walk(scope: Scope): Found {
        val pids = procRoot.list()?.mapNotNull { it.toIntOrNull() }?.sorted() ?: error("cannot list $procRoot")
        val victims = ArrayList<Seen>()
        val launchers = ArrayList<Seen>()
        val foreign = ArrayList<Seen>()
        val others = ArrayList<Seen>()
        var unreadable = 0
        for (pid in pids) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("scan given up")
            if (pid == myPid) continue
            val cmdline = readCmdline(pid)
            if (cmdline == null) {
                unreadable++
                continue
            }
            val isHost = scope == Scope.ALL && isRecorderCandidate(cmdline)
            val isScrcpy = scope == Scope.SCRCPY_ONLY && cmdline.contains(OwnScrcpyServer.SERVER_CLASS)
            if (!isHost && !isScrcpy) continue
            // A candidate by its command line: what the kill must find unchanged. An unreadable start time or uid is unknown.
            val fields = statFields(pid)
            val start = fields?.getOrNull(START_FIELD)
            val uid = readUid(pid)
            if (start == null || uid == null) {
                unreadable++
                continue
            }
            val description = describe(pid, cmdline, fields)
            if (isScrcpy) {
                // Ours only by its own CLASSPATH. An environment we cannot read is unknown: not killed, counted.
                val environ = readEnviron(pid)
                val classpath = environ?.let { OwnScrcpyServer.classpathOf(it) }
                val seen = Seen(pid, cmdline, start, uid, description, classpath)
                when {
                    environ == null -> unreadable++
                    !OwnScrcpyServer.isOurs(classpath, appId) -> others += seen
                    uid !in RECORDER_UIDS -> foreign += seen
                    else -> victims += seen
                }
                continue
            }
            val seen = Seen(pid, cmdline, start, uid, description)
            when (RecorderProcessFilter.classify(cmdline, appId)) {
                RecorderProcessFilter.Class.OURS -> if (uid !in RECORDER_UIDS) foreign += seen else victims += seen
                RecorderProcessFilter.Class.UNREADABLE -> unreadable++
                RecorderProcessFilter.Class.NOT_OURS ->
                    // The launcher shell and a self-check only mention the class; another build's or app's recorder is "others".
                    if (RecorderProcessFilter.looksLikeRecorder(cmdline.substringBefore('\u0000')) && !isSelfCheck(cmdline)) others += seen else launchers += seen
            }
        }
        return Found(victims, launchers, foreign, others, unreadable, statFields(myPid)?.getOrNull(1) ?: "?")
    }

    /** `/proc/<pid>/environ` (NUL-separated), or null when it cannot be read (a root-owned process seen by a shell host). */
    private fun readEnviron(pid: Int): String? = try {
        readText(File(procRoot, "$pid/environ"))
    } catch (_: Exception) {
        null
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
        // Only the process's NAME is printed, but it is worked out from the arguments: cut at 120 characters the install directory fell off
        // and our own older recorder read as "not CallVault's" (BabApps #519).
        val argv = cmdline.replace('\u0000', ' ').trim().take(DESCRIBE_ARGV_CHARS)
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
        private const val DAEMON_CLASS = RecorderProcessFilter.DAEMON_CLASS
        private const val PACKAGE_PREFIX = "com.baba.callvault"

        /** Enough of a command line for the name to be told from its install directory (the kernel allows 4096). */
        private const val DESCRIBE_ARGV_CHARS = 1024

        /**
         * A process worth LOOKING at by its command line (NUL-separated): our daemon's class anywhere on it, or a process named
         * `com.baba.callvault…:recorder`. Whether it is OURS to kill is [RecorderProcessFilter.classify]'s call, never this one's.
         */
        fun isRecorderCandidate(cmdline: String): Boolean {
            if (cmdline.isEmpty()) return false
            if (cmdline.replace('\u0000', ' ').contains(DAEMON_CLASS)) return true
            // Also a name given as a PATH (a decoy, a copy of `sh`): not ours to kill, but said in the "leaving" line instead of skipped (BabApps #519).
            val argv0 = cmdline.substringBefore('\u0000').trim().substringAfterLast('/')
            return argv0.startsWith(PACKAGE_PREFIX) && argv0.endsWith(":recorder")
        }

        private fun isSelfCheck(cmdline: String) = cmdline.split('\u0000', ' ').any { it.trim() == RecorderProcessFilter.SELF_CHECK_ARG }
    }
}
