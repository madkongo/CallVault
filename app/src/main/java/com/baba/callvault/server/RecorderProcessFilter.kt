/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Tells one of OUR recorder hosts from every other process (W3-G13 §4.1, N2-045).
 *
 * `pgrep -f com.baba.callvault.server.RecorderServer` matches the whole command line, so it also matches the adb shell
 * that launched the daemon (BabApps #95), a `--selfcheck` run, another build of the app (`.instrtest`, same class name, its own
 * install directory) and any process that merely carries the words. The answer here is a closed three-way:
 *
 * | argv | class |
 * |---|---|
 * | argv0 is exactly `<appId>:recorder` | OURS |
 * | argv0 `app_process*`, an element is the daemon class, and the NEXT element is a path whose parent directory name starts with `<appId>-` | OURS |
 * | argv0 `app_process*`, the daemon class, nothing after it or an argument that is no absolute path | OURS |
 * | argv0 `app_process*` with `--nice-name=<appId>:recorder` (Shizuku's starter, before its rename) | OURS |
 * | argv0 `app_process*`, the daemon class, a next element that is a path outside our install directory | NOT_OURS |
 * | argv0 `sh` / `setsid` (the launcher shell, #95), any `--selfcheck`, any other `:recorder` or `app_process` | NOT_OURS |
 * | null, blank | UNREADABLE |
 *
 * Each caller chooses what UNREADABLE means for it: the clear leaves it alone, the spare check keeps its conservative "a host".
 */
object RecorderProcessFilter {

    /** The self-check run of the recorder's main (G06-D); it is never a host and must not be killed mid-check. */
    const val SELF_CHECK_ARG = "--selfcheck"

    /** The class `app_process` starts for our daemon. */
    const val DAEMON_CLASS = "com.baba.callvault.server.RecorderServer"

    enum class Class { OURS, NOT_OURS, UNREADABLE }

    /** [cmdline] is `/proc/<pid>/cmdline` (NUL-separated); [appId] is the application id this process answers for. */
    fun classify(cmdline: String?, appId: String): Class {
        if (cmdline.isNullOrBlank()) return Class.UNREADABLE
        if (cmdline.split('\u0000', ' ').any { it.trim() == SELF_CHECK_ARG }) return Class.NOT_OURS
        val argv = cmdline.split('\u0000').map { it.trim() }.filter { it.isNotEmpty() }
        val argv0 = argv.firstOrNull() ?: return Class.UNREADABLE
        val names = OwnProcessNames(appId)
        if (names.isRecorderName(argv0)) return Class.OURS
        if (!argv0.substringAfterLast('/').startsWith("app_process")) return Class.NOT_OURS
        // A host started through Shizuku's starter names its process on the command line before the name takes effect.
        if (argv.any { it == "--nice-name=${names.recorderName}" }) return Class.OURS
        val at = argv.indexOf(DAEMON_CLASS)
        if (at < 0) return Class.NOT_OURS
        // Only a PATH of another install proves another package; an argument that is no absolute path names no install at all.
        val next = argv.getOrNull(at + 1)?.takeIf { it.startsWith("/") } ?: return Class.OURS
        return if (names.isOwnApkPath(next)) Class.OURS else Class.NOT_OURS
    }

    /**
     * Whether [argv0] has the SHAPE of a recorder host (an `app_process` or a `:recorder`), whoever owns it. For the bug report's
     * list only (it prints, it never kills): the report labels each one itself.
     */
    fun looksLikeRecorder(argv0: String): Boolean {
        val base = argv0.trim().substringAfterLast('/')
        return base.startsWith("app_process") || base.endsWith(":recorder")
    }
}
