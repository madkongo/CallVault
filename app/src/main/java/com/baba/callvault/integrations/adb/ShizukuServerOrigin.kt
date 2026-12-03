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

    /**
     * One shell command, the candidate dirs as positional words. `grep -q` and the `2>/dev/null` are deliberate: shell cannot read
     * most `environ` files, the device grep then exits 2 even when it found a match, and the first draft (`grep -l ... && echo hit`)
     * therefore never said hit (PIN-1a spike). `-q` answers 0 on a match whatever else it could not read. The trailing `/` keeps a
     * dir from matching another dir it is only a prefix of. [dirs] must already be [ShizukuStarterPaths.isShellSafe].
     */
    fun command(dirs: List<String>, procRoot: String = PROC_ROOT): String {
        val words = dirs.joinToString(" ") { "'$it'" }
        return "set -- $words; for d in \"\$@\"; do grep -qsF -- \"CLASSPATH=\$d/\" $procRoot/[0-9]*/environ 2>/dev/null && echo \"$HIT\$d\"; done; echo $END"
    }

    /** Reads [output] for the questions asked about [dirs]. A missing end marker is a cut-off read: unknown, whatever else it said. */
    fun parse(output: String?, dirs: List<String>): ShizukuOrigin {
        val lines = output?.lines()?.map { it.trim() }.orEmpty()
        if (END !in lines) return ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER)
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
