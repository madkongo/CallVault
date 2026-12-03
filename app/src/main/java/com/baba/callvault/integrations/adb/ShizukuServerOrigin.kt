/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * The read of a running Shizuku server's origin (W3-G13 §4.3, N2-044): which candidate manager install dir the server was started
 * from. The proof is the server's own environment (`CLASSPATH=<install dir>/base.apk`, PIN-1a, measured on an emulator on 2026-12-03:
 * shell reads an adb-started server's `environ`), never a package name.
 *
 * **Limit, stated:** the proof defends against apps. A uid-2000 process can forge an `environ` (it is shell already), which at worst
 * makes the result unproven, or proves a dir that only shell-level code could have set up.
 */
internal object ShizukuServerOrigin {
    /**
     * The cap on the whole read. It was 1.5 s; the emulator smoke of 2026-12-03 could not tell whether that cap was what cut the read
     * (the log said only "did not answer"), and a loaded phone needs seconds for one adb shell. The read runs before a settings-driven
     * restart with the call veto asked again right after it, never on the call path, so a longer wait costs the user nothing.
     */
    const val READ_CAP_MS = 4_000L
    const val PROC_ROOT = "/proc"
    private const val HIT = "hit:"
    private const val END = "end"
    private const val NO_PID = "nopid"
    private const val NO_ENV = "noenv"
    const val PID_SOURCE = "pidof shizuku_server"

    /**
     * One shell command, the candidate dirs as positional words. It reads ONLY the environ of the pid(s) of `shizuku_server`
     * ([pidSource]), so another shell process that merely holds a `CLASSPATH` (a client app's user service) proves nothing, and it
     * matches the line `CLASSPATH=<dir>/...` as a whole variable at its start (the environ is split on NUL), so `BOOTCLASSPATH=` or a
     * longer value cannot match. A shell `case` pattern with the dir quoted compares it literally. No `grep` is involved, so the
     * device grep's exit status 2 on unreadable files (PIN-1a spike: it made the first draft always answer UNPROVEN) cannot matter.
     * The trailing `/` keeps a dir from matching another dir it is only a prefix of. No pid, or no pid whose uid is the shell's 2000 or root's 0 (a decoy app's process named like the server is skipped) -> `nopid` (unknown). Output is by
     * `printf`, not `echo`. [dirs] must already be [ShizukuStarterPaths.isShellSafe].
     */
    fun command(dirs: List<String>, procRoot: String = PROC_ROOT, pidSource: String = PID_SOURCE): String {
        val words = dirs.joinToString(" ") { "'$it'" }
        return "set -- $words; n=0; " +
            "for pid in \$($pidSource); do " +
            // Only a server started by the shell (2000) or root counts: an app that names its own process shizuku_server is skipped.
            "u=; { while read -r k v r; do if [ \"\$k\" = 'Uid:' ]; then u=\$v; break; fi; done; } 2>/dev/null < \"$procRoot/\$pid/status\"; " +
            "case \"\$u\" in 2000|0) ;; *) continue;; esac; n=\$((n+1)); " +
            "e=\$({ tr '\\0' '\\n' < \"$procRoot/\$pid/environ\"; } 2>/dev/null) || { printf '$NO_ENV\\n'; continue; }; " +
            "printf '%s\\n' \"\$e\" | while IFS= read -r l; do for d in \"\$@\"; do case \"\$l\" in \"CLASSPATH=\$d/\"*) printf '$HIT%s\\n' \"\$d\";; esac; done; done; done; " +
            "if [ \"\$n\" = 0 ]; then printf '$NO_PID\\n'; fi; " +
            "printf '$END\\n'"
    }

    /**
     * True once [text] holds the end marker as a whole line: the command has said everything it will say. The reader stops here and
     * never waits for the stream to close: libadb keeps a stream open for its reader when the output and the close arrive together
     * (a 0.1 s command), so waiting for EOF waited out the whole cap (2026-12-03, TIMED_OUT in 2 of 3 runs).
     */
    fun isComplete(text: String): Boolean = text.lineSequence().any { it.trim() == END }

    /** What one run of the command gave: the text it printed, or the typed reason there is none. */
    sealed class ShellAnswer {
        data class Text(val text: String) : ShellAnswer()
        data class Failed(val why: OriginWhy, val cause: Throwable? = null) : ShellAnswer()
    }

    /**
     * Reads [output] for the questions asked about [dirs]. Every way it can fail to answer has its own reason: nothing at all,
     * no end marker (a cut-off read), no server pid, an environment the shell could not open. A missing end marker is a
     * cut-off read: unknown, whatever else it said. An unreadable environment is unknown too, even beside a hit (fail closed).
     */
    fun parse(output: String?, dirs: List<String>): ShizukuOrigin {
        if (output.isNullOrBlank()) return ShizukuOrigin.Unknown(OriginWhy.EMPTY_OUTPUT)
        val lines = output.lines().map { it.trim() }
        if (END !in lines) return ShizukuOrigin.Unknown(OriginWhy.NO_END_MARKER)
        if (NO_PID in lines) return ShizukuOrigin.Unknown(OriginWhy.NO_SERVER_PID)
        if (NO_ENV in lines) return ShizukuOrigin.Unknown(OriginWhy.UNREADABLE)
        val hits = lines.filter { it.startsWith(HIT) }.map { it.removePrefix(HIT) }.filter { it in dirs }.distinct()
        return when (hits.size) {
            0 -> ShizukuOrigin.Unproven(OriginWhy.NO_MATCH)
            1 -> ShizukuOrigin.Proven(hits.single())
            else -> ShizukuOrigin.Unproven(OriginWhy.AMBIGUOUS)
        }
    }

    /** Runs the question over [run] (which has its own cap and says why when it did not answer). Never throws. */
    fun read(dirs: List<String>, run: (String) -> ShellAnswer): ShizukuOrigin {
        val safe = dirs.filter(ShizukuStarterPaths::isShellSafe).distinct()
        if (safe.isEmpty()) return ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES)
        val answer = try { run(command(safe)) } catch (e: Exception) { ShellAnswer.Failed(OriginWhy.NO_ANSWER, e) }
        return when (answer) {
            is ShellAnswer.Failed -> ShizukuOrigin.Unknown(answer.why, answer.cause)
            is ShellAnswer.Text -> parse(answer.text, safe)
        }
    }
}
