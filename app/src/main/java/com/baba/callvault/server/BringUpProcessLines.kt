/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.WdWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SwitchLines

/**
 * The recorder-looking rows of the shell's `ps` dump, for the bring-up line (BabApps #95, #484 A2). Each row keeps its user (a closed word), its
 * pid and parent pid, its start clock and what the process is, by [Arg.process]: a closed name such as `app_process (CallVault's recorder)`, never
 * its arguments (they hold the APK's install path).
 */
internal object BringUpProcessLines {

    private const val MAX_PROCESS_LINES = 30
    private val WHITESPACE = Regex("\\s+")
    private val CLOCK = Regex("(\\d{2}):(\\d{2}):(\\d{2})")

    fun of(psDump: String?): SafeLine {
        if (psDump.isNullOrBlank()) return SafeLine.of(SwitchLines.SW_PS_UNREADABLE)
        val rows = psDump.lineSequence().map { it.trim().replace(WHITESPACE, " ") }
            .filter { it.contains("callvault") || it.contains("app_process") || it.contains("setsid") }
            .map(::row)
            .toList()
        if (rows.isEmpty()) return SafeLine.of(SwitchLines.SW_PS_NONE)
        return SafeLine.of(SwitchLines.SW_PS_LIST, Arg.list(rows.take(MAX_PROCESS_LINES).map { Arg.line(it) }, ListSep.BAR))
    }

    /** `shell 12345 678 10:12:34 app_process -Djava...` as `shell pid=12345 ppid=678 stime=10:12:34 app_process (CallVault's recorder)`. */
    internal fun row(line: String): SafeLine {
        val parts = line.split(' ', limit = 5)
        if (parts.size < 5 || parts[1].any { !it.isDigit() } || parts[2].any { !it.isDigit() }) return SafeLine.of(SwitchLines.SW_PS_RAW, Arg.process(line, null))
        val pid = parts[1].toIntOrNull()
        val ppid = parts[2].toIntOrNull()
        if (pid == null || ppid == null) return SafeLine.of(SwitchLines.SW_PS_RAW, Arg.process(line, null))
        val kind = installKind(parts[4]) ?: return SafeLine.of(SwitchLines.SW_PS_ROW, user(parts[0]), Arg.pid(pid), Arg.pid(ppid), stime(parts[3]), Arg.process(parts[4], parts[0]))
        return SafeLine.of(SwitchLines.SW_PS_ROW_APK, user(parts[0]), Arg.pid(pid), Arg.pid(ppid), stime(parts[3]), Arg.process(parts[4], parts[0]), SwitchWords.word(kind))
    }

    /** Where the recorder's APK came from, as a closed word (never the path): null when the arguments name no CallVault APK. */
    internal fun installKind(args: String): SwitchLines? {
        if (!args.contains("callvault") || !args.contains(".apk")) return null
        return when {
            args.contains("/data/app/") -> SwitchLines.SW_PS_APK_INSTALLED
            args.contains("/data/local/tmp") || args.contains("/sdcard") || args.contains("/storage/") -> SwitchLines.SW_PS_APK_PUSHED
            else -> SwitchLines.SW_PS_APK_OTHER
        }
    }

    private fun user(name: String): Arg = SwitchWords.word(
        when {
            name == "shell" -> SwitchLines.SW_PS_USER_SHELL
            name == "root" -> SwitchLines.SW_PS_USER_ROOT
            name == "system" -> SwitchLines.SW_PS_USER_SYSTEM
            USER_APP.matches(name) -> SwitchLines.SW_PS_USER_APP
            else -> SwitchLines.SW_PS_USER_OTHER
        },
    )

    private val USER_APP = Regex("u\\d{1,3}_a\\d{1,6}")

    private fun stime(text: String): Arg {
        val m = CLOCK.matchEntire(text) ?: return SwitchWords.word(SwitchLines.SW_PS_STIME_OTHER)
        val (h, mi, s) = m.destructured
        return Arg.line(SafeLine.of(SwitchLines.SW_PS_CLOCK, WdWords.two(h.toInt()), WdWords.two(mi.toInt()), WdWords.two(s.toInt())))
    }
}
