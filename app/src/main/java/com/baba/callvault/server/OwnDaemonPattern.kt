/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The two adb-shell commands the launcher runs to find and end stale recorder daemons, narrowed to THIS app's install directory
 * (W3-G13 §4.1, N2-045). The old pattern matched the class name alone, so it also ended another build's daemon
 * (`.instrtest`, same class, its own install directory).
 *
 * The pattern is the class, a space, anything, a slash and `<appId escaped>-` (see [pgrepPattern]): the class, then (somewhere after it) a path component that starts with
 * `<appId>-`, which is the install directory the daemon was launched from (its APK is the first argument). `[S]` keeps the
 * command's own line from matching itself. Only `.*`, `\.` and a bracket are used, so it reads the same under basic and extended
 * regular expressions (the phone's `pgrep` flavour is not assumed). The shell loop cannot re-read a command line right before
 * `kill`; it runs as the shell user and reaches only shell processes that carry our class and our install directory, so a reused
 * pid there is another shell process of ours, never another app (W3-G13 §4.1).
 */
internal object OwnDaemonPattern {

    /** The `pgrep -f` pattern for [appId] (dots escaped). */
    fun pgrepPattern(appId: String): String = "Recorder[S]erver .*/${appId.replace(".", "\\.")}-"

    /** Ends the matches. Run only on the launch path, after the shell answers. */
    fun killStale(appId: String): String =
        "p=\$(pgrep -f '${pgrepPattern(appId)}' 2>/dev/null); [ -n \"\$p\" ] && kill \$p 2>/dev/null; true"

    /** One `<pid> <argv...>` line per match, then the closing marker (a cut-short read is not "no daemon"). */
    fun listDaemons(appId: String, endMarker: String): String =
        "for p in \$(pgrep -f '${pgrepPattern(appId)}' 2>/dev/null); do " +
            "echo \"\$p \$(tr '\\0' ' ' < /proc/\$p/cmdline 2>/dev/null)\"; done; echo $endMarker"
}
