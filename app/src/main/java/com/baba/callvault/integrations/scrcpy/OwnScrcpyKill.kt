/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.scrcpy

/**
 * The adb-shell command that ends OUR leftover scrcpy servers and no others (W3-G13 §4.2, N2-045).
 *
 * The old command ended every `com.genymobile.scrcpy.Server` by name, including a desktop-style scrcpy the user had started over
 * adb. This one lists the servers (`pgrep`, read-only), reads each one's own `CLASSPATH` from `/proc/<pid>/environ`, and kills it
 * only when that CLASSPATH is ONE entry naming a jar CallVault put there: `scrcpy-*-server.jar` directly in the app's own files
 * folder, or `cv-scrcpy*.bin` directly in `/data/local/tmp/` (the recorder's copy). An environment that cannot be read, a missing
 * CLASSPATH, a list of entries, a nested path or a `..` is not ours and is not killed. The folder reaches the shell as a quoted
 * argument of the function, never spliced into a pattern. The shell cannot re-read before `kill`; it can reach only shell-uid
 * processes, and a reused pid there is another shell process, never another app's.
 */
internal object OwnScrcpyKill {

    private const val SHELL_DIR = "/data/local/tmp/"

    /**
     * The command for a server folder [appFilesDir] (absolute, no trailing slash), or null when the folder cannot be quoted safely
     * (nothing is then killed: a clear that cannot be written precisely does not run). [procRoot] is `/proc` on a phone.
     */
    fun command(appFilesDir: String, procRoot: String = "/proc"): String? {
        if (!appFilesDir.startsWith("/") || appFilesDir.any { it == '\'' || it == '\u0000' || it == '\n' }) return null
        if (!procRoot.startsWith("/") || procRoot.any { it == '\'' || it == '\u0000' || it == '\n' }) return null
        return SCRIPT.replace('§', '$')
            .replace("@APPDIR@", "'${appFilesDir.trimEnd('/')}/'")
            .replace("@SHELLDIR@", "'$SHELL_DIR'")
            .replace("@PROC@", "'$procRoot'")
    }

    // `§` stands for the shell's dollar sign so the Kotlin string needs no escaping. `own DIR PREFIX SUFFIX` is true when the CLASSPATH
    // line is exactly DIR + one file name (no slash, colon or `..`) that starts with PREFIX and ends with SUFFIX.
    private const val SCRIPT =
        "own() { case \"§c\" in \"CLASSPATH=§1§2\"*\"§3\") r=§{c#\"CLASSPATH=§1\"}; case \"§r\" in */*|*:*|*..*) return 1;; esac; return 0;; esac; return 1; }; " +
            "for p in §(pgrep -f 'com.genymobile.scrcpy.Ser[v]er' 2>/dev/null); do " +
            "c=§(tr '\\0' '\\n' < @PROC@/§p/environ 2>/dev/null | grep '^CLASSPATH='); " +
            "[ -n \"§c\" ] || continue; " +
            "if own @APPDIR@ scrcpy- -server.jar || own @SHELLDIR@ cv-scrcpy .bin; then kill §p 2>/dev/null; fi; " +
            "done; true"
}
