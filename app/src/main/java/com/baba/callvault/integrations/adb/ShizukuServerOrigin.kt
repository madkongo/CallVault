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
    const val READ_CAP_MS = 1_500L
    const val PROC_ROOT = "/proc"
    private const val HIT = "hit:"
    private const val END = "end"
    private const val NO_PID = "nopid"
    const val PID_SOURCE = "pidof shizuku_server"

    /**
     * One shell command, the candidate dirs as positional words. It reads ONLY the environ of the pid(s) of `shizuku_server`
     * ([pidSource]), so another shell process that merely holds a `CLASSPATH` (a client app's user service) proves nothing, and it
     * matches the line `CLASSPATH=<dir>/...` as a whole variable at its start (the environ is split on NUL), so `BOOTCLASSPATH=` or a
     * longer value cannot match. A shell `case` pattern with the dir quoted compares it literally. No `grep` is involved, so the
     * device grep's exit status 2 on unreadable files (PIN-1a spike: it made the first draft always answer UNPROVEN) cannot matter.
     * The trailing `/` keeps a dir from matching another dir it is only a prefix of. No pid -> `nopid` (unknown). Output is by
     * `printf`, not `echo`. [dirs] must already be [ShizukuStarterPaths.isShellSafe].
     */
    fun command(dirs: List<String>, procRoot: String = PROC_ROOT, pidSource: String = PID_SOURCE): String {
        val words = dirs.joinToString(" ") { "'$it'" }
        return "set -- $words; p=\$($pidSource); " +
            "if [ -z \"\$p\" ]; then printf '$NO_PID\\n'; else " +
            "for pid in \$p; do { tr '\\0' '\\n' < \"$procRoot/\$pid/environ\"; } 2>/dev/null | " +
            "while IFS= read -r l; do for d in \"\$@\"; do case \"\$l\" in \"CLASSPATH=\$d/\"*) printf '$HIT%s\\n' \"\$d\";; esac; done; done; done; fi; " +
            "printf '$END\\n'"
    }

    /** Reads [output] for the questions asked about [dirs]. A missing end marker is a cut-off read: unknown, whatever else it said. */
    fun parse(output: String?, dirs: List<String>): ShizukuOrigin {
        val lines = output?.lines()?.map { it.trim() }.orEmpty()
        if (END !in lines) return ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER)
        if (NO_PID in lines) return ShizukuOrigin.Unknown(OriginWhy.NO_SERVER_PID)
        val hits = lines.filter { it.startsWith(HIT) }.map { it.removePrefix(HIT) }.filter { it in dirs }.distinct()
        return when (hits.size) {
            0 -> ShizukuOrigin.Unproven(OriginWhy.NO_MATCH)
            1 -> ShizukuOrigin.Proven(hits.single())
            else -> ShizukuOrigin.Unproven(OriginWhy.AMBIGUOUS)
        }
    }

    /** Runs the question over [run] (which has its own cap and returns null when it did not answer). Never throws. */
    fun read(dirs: List<String>, run: (String) -> String?): ShizukuOrigin {
        val safe = dirs.filter(ShizukuStarterPaths::isShellSafe).distinct()
        if (safe.isEmpty()) return ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES)
        val output = try { run(command(safe)) } catch (e: Exception) { null }
        return parse(output, safe)
    }
}
