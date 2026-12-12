/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

/**
 * Which logcat lines are OURS (G12-B, design W3-G12 §3.9, security R2-9, R3-6, review R3-M3): by our tag prefix and our
 * uid, never by pid alone. The dump is taken with `-v threadtime -v uid`, which puts the writer's uid in front of the pid;
 * the B3 device run pins on cv-a11/a14/a16/a17 whether it is a number or a name.
 *
 * - With the uid: a line is ours when its uid is the app's, OR its tag starts with `CV:` AND its uid is 2000 or 0 (the
 *   recorder runs as the shell user or root; the `CV:` condition keeps other shell processes out).
 * - With no uid column, or a name that cannot be resolved: ours only when its tag starts with `CV:` AND its pid is one of
 *   our processes in the `ps` taken in the same dump. A line of ours from a process that has already died is then not
 *   ours (a skeleton); the debug log and the always-on files still hold it.
 */
object LogUid {

    /** A uid column's value: a number, a resolvable name, or a name we cannot turn into a number. */
    sealed interface Column {
        data class Uid(val uid: Int) : Column
        data class Symbolic(val name: String) : Column
        data object Absent : Column
    }

    private const val PER_USER_RANGE = 100_000
    private const val FIRST_APPLICATION_UID = 10_000
    private const val FIRST_ISOLATED_UID = 90_000
    private const val MAX_USER = 9_999
    private const val MAX_APP_ID = 89_999

    /** `root` 0, `shell` 2000, `system` 1000, `u<N>_a<M>`, `u<N>_i<M>`, or a plain number; anything else is null. */
    fun parse(token: String): Int? {
        AID_NAMES[token]?.let { return it }
        if (token.isNotEmpty() && token.length <= MAX_NUMBER_CHARS && token.all { it in '0'..'9' }) return token.toIntOrNull()
        val m = USER_APP.matchEntire(token) ?: return null
        val user = m.groupValues[1].toIntOrNull()?.takeIf { it <= MAX_USER } ?: return null
        val id = m.groupValues[3].toIntOrNull() ?: return null
        val base = if (m.groupValues[2] == "a") FIRST_APPLICATION_UID else FIRST_ISOLATED_UID
        if (m.groupValues[2] == "a" && id > MAX_APP_ID - FIRST_APPLICATION_UID) return null
        return user * PER_USER_RANGE + base + id
    }

    /**
     * The system uids logcat prints by name (round 2, review L5): AOSP logprint.cpp prints a uid's name only when it is at
     * most 5 characters (`root`, `shell`, `radio`, `media` …), from android_filesystem_config.h's AIDs; `system` is printed
     * as 1000 but accepted too. Mapped to their numbers, so a `radio` line is read as uid 1001, never as "uid not available".
     */
    private val AID_NAMES = mapOf(
        "root" to 0, "system" to 1000, "radio" to 1001, "input" to 1004, "audio" to 1005, "log" to 1007, "mount" to 1009,
        "wifi" to 1010, "adb" to 1011, "media" to 1013, "dhcp" to 1014, "vpn" to 1016, "usb" to 1018, "drm" to 1019,
        "gps" to 1021, "nfc" to 1027, "shell" to 2000, "cache" to 2001, "diag" to 2002, "misc" to 9998,
    )

    private val USER_APP = Regex("""u(\d{1,4})_([ai])(\d{1,5})""")
    private const val MAX_NUMBER_CHARS = 9

    fun column(raw: String?): Column = when {
        raw == null -> Column.Absent
        else -> parse(raw)?.let { Column.Uid(it) } ?: Column.Symbolic(raw)
    }

    /** How a line was judged ours or not, for the report's `ours by:` header. */
    enum class By { UID, TAG_AND_PROCESS }

    /**
     * Whether a line with [tag], [pid] and uid [column] is ours. [appUid] is the app's uid; [ourPids] the pids of our
     * processes in this dump's `ps` (used only when the column cannot be read).
     */
    fun isOurs(tag: String, pid: Int, column: Column, appUid: Int, ourPids: Set<Int>): Pair<Boolean, By> {
        val own = tag.startsWith(OWN_TAG_PREFIX)
        return when (column) {
            is Column.Uid -> (column.uid == appUid || (own && (column.uid == SHELL_UID || column.uid == ROOT_UID))) to By.UID
            else -> (own && pid in ourPids) to By.TAG_AND_PROCESS
        }
    }

    /**
     * The pids of our processes in `ps -A -o PID,ARGS` (or `USER,PID,ARGS`) output: the app, `:drive`, any `<package>:`
     * process, and a recorder `app_process` whose arguments name our package.
     */
    fun ourPids(psOutput: String?, packageName: String): Set<Int> {
        if (psOutput.isNullOrBlank()) return emptySet()
        val out = HashSet<Int>()
        for (raw in psOutput.lineSequence()) {
            val parts = raw.trim().split(WHITESPACE)
            val pidAt = parts.indexOfFirst { p -> p.isNotEmpty() && p.all { it in '0'..'9' } }
            if (pidAt < 0 || pidAt + 1 >= parts.size) continue
            val pid = parts[pidAt].toIntOrNull() ?: continue
            val argv0 = parts[pidAt + 1]
            val args = parts.drop(pidAt + 1)
            val isApp = argv0 == packageName || argv0.startsWith("$packageName:")
            val isRecorder = argv0.substringAfterLast('/').startsWith("app_process") && args.any { it.startsWith(packageName) }
            if (isApp || isRecorder) out += pid
        }
        return out
    }

    private val WHITESPACE = Regex("""\s+""")
    const val OWN_TAG_PREFIX = "CV:"
    private const val SHELL_UID = 2000
    private const val ROOT_UID = 0
}
