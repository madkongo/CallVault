/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.security.MessageDigest
import java.util.Calendar

/**
 * The recorder's probes around a change of Wireless debugging (BabApps #434, G04-A). It runs as the shell user, so it can read what the app
 * cannot: the access point, the system log, the other shell-uid processes and the focused window. It answers one short line of verdicts
 * ([collect]); the app turns it into evidence and attributes the change. Fixed commands, absolute paths, no caller-supplied text on a
 * command line (the one number, a timestamp, is formatted here from a long).
 *
 * 📐 The formats parsed here are assumed from AOSP and toybox, NOT measured on a phone: BabApps #434 step D1 measures the exact strings on
 * the OnePlus 9 Pro. Until then a probe that finds nothing it recognises says `na` or "none", and the app never takes that for a "no" without
 * a probe that did answer: a verdict missing evidence is UNKNOWN and is asked about, never acted on.
 */
object WdEvidenceProbe {
    private const val WINDOW_MS = 15_000L
    private const val READ_CAP_MS = 1_500L
    private const val TOTAL_CAP_MS = 3_000L
    private const val SH = "/system/bin/sh"

    /** The one-line answer for a change at [atEpochMs]. Bounded as a whole; a read that does not answer is `na`. */
    fun collect(atEpochMs: Long, ownPackage: String, nowMs: Long = System.currentTimeMillis()): String {
        val deadline = System.nanoTime() + TOTAL_CAP_MS * 1_000_000L
        fun read(command: Array<String>): String? {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0) return null
            return runCatching { BoundedProcess.run(command, minOf(READ_CAP_MS, left)) { it.bufferedReader().readText().take(MAX_CHARS) } }
                .getOrNull()?.takeIf { !it.timedOut }?.value
        }
        val wifi = read(arrayOf("/system/bin/cmd", "wifi", "status"))
        val log = read(arrayOf("/system/bin/logcat", "-b", "system", "-d", "-T", epochArg(atEpochMs - WINDOW_MS), "-s", "AdbDebuggingManager:*", "adbd:*"))
        val ps = read(arrayOf("/system/bin/ps", "-A", "-o", "USER,PID,STIME,ARGS"))
        val window = read(arrayOf(SH, "-c", "/system/bin/dumpsys window | grep -E 'mCurrentFocus'"))
        val bssid = wifi?.let { bssidHash(it) }
        return listOf(
            "v1",
            "bssid=${bssid ?: "na"}",
            "adbmgr=${log?.let { if (networkChangeLogged(it)) "net" else "none" } ?: "na"}",
            "tls=${log?.let { if (foreignTlsConnect(it)) "foreign" else "none" } ?: "na"}",
            "proc=${ps?.let { rows -> foreignShellProcessStarted(rows, atEpochMs, ownPackage, nowMs)?.let { if (it) "foreign" else "none" } } ?: "na"}",
            "shizuku=${ps?.let { rows -> shizukuServerStarted(rows, atEpochMs, nowMs)?.let { if (it) "changed" else "none" } } ?: "na"}",
            "focus=${window?.let { focusOf(it) } ?: "na"}",
        ).joinToString(";")
    }

    private const val MAX_CHARS = 200_000

    /** logcat accepts `-T <seconds>.<millis>` since the epoch. Only digits and a dot ever reach the command line. */
    internal fun epochArg(epochMs: Long): String {
        val ms = maxOf(0L, epochMs)
        return "${ms / 1000}.${(ms % 1000).toString().padStart(3, '0')}"
    }

    private val BSSID = Regex("""BSSID:\s*((?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2})""")

    /** A short hash of the access point from `cmd wifi status`, or null (not connected, or hidden as 02:00:00:00:00:00). Never the BSSID itself. */
    internal fun bssidHash(status: String): String? {
        val bssid = BSSID.find(status)?.groupValues?.get(1)?.lowercase() ?: return null
        if (bssid == "02:00:00:00:00:00") return null
        return MessageDigest.getInstance("SHA-256").digest(bssid.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
    }

    private val NETWORK_CHANGE = Regex(
        """(?i)(network|wi-?fi|bssid|\bap\b).{0,80}(chang|disconnect|lost|disabl)|(disabl|stopp).{0,80}(wi-?fi|network|adbwifi)""",
    )

    /** The system's own AdbDebuggingManager logged that the network changed or that it is disabling wireless debugging for that. */
    internal fun networkChangeLogged(log: String): Boolean =
        log.lineSequence().any { it.contains("AdbDebuggingManager") && NETWORK_CHANGE.containsMatchIn(it) }

    private val TLS_CONNECT = Regex("""(?i)(tls|wireless|wifi).{0,80}(connect|authenticat|accept)""")

    /**
     * An ADB TLS connect in the window. The recorder is alive while it is asked, and the app opens its own connection only to launch one, so a
     * connect seen now is another tool's (Shizuku, a PC). 📐 Unmeasured; see D1.
     */
    internal fun foreignTlsConnect(log: String): Boolean =
        log.lineSequence().any { (it.contains("adbd") || it.contains("AdbDebuggingManager")) && TLS_CONNECT.containsMatchIn(it) }

    private val SHELL_TOOLS = setOf("ps", "sh", "logcat", "cmd", "dumpsys", "settings", "grep", "sed", "head", "tail", "toybox", "toolbox", "awk")

    private class Row(val user: String, val stime: String, val args: String)

    private fun rows(ps: String): List<Row> = ps.lineSequence().drop(1).mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"), limit = 4)
        if (parts.size < 4) null else Row(parts[0], parts[2], parts[3])
    }.toList()

    /** Seconds since local midnight from a toybox STIME of `HH:MM:SS` or `HH:MM`; null for any other form (an older process shows a date). */
    internal fun secondsOfDay(stime: String): Int? {
        val m = Regex("""^(\d{1,2}):(\d{2})(?::(\d{2}))?$""").find(stime) ?: return null
        val (h, mi, s) = m.destructured
        return h.toInt() * 3600 + mi.toInt() * 60 + (s.takeIf { it.isNotEmpty() }?.toInt() ?: 0)
    }

    private fun secondsOfDayAt(epochMs: Long): Int {
        val c = Calendar.getInstance().apply { timeInMillis = epochMs }
        return c.get(Calendar.HOUR_OF_DAY) * 3600 + c.get(Calendar.MINUTE) * 60 + c.get(Calendar.SECOND)
    }

    private fun startedWithin(stime: String, atEpochMs: Long): Boolean? {
        val started = secondsOfDay(stime) ?: return null
        val at = secondsOfDayAt(atEpochMs)
        val diff = minOf(Math.floorMod(started - at, 86_400), Math.floorMod(at - started, 86_400))
        val sloppy = if (stime.count { it == ':' } == 1) 60 else 0 // HH:MM has no seconds
        return diff <= WINDOW_MS / 1000 + sloppy
    }

    /**
     * True when a shell-uid process that is not ours began within the window; false when none did; null when the list cannot be read in a form
     * that has start times ([nowMs] is unused today and kept for the day the list shows dates).
     */
    internal fun foreignShellProcessStarted(ps: String, atEpochMs: Long, ownPackage: String, @Suppress("UNUSED_PARAMETER") nowMs: Long): Boolean? {
        val shellRows = rows(ps).filter { it.user == "shell" }
        // A list that shows no time of day for any shell process (every one prints a date) cannot say what began just now.
        if (shellRows.isEmpty() || shellRows.none { secondsOfDay(it.stime) != null }) return null
        return shellRows.any { row ->
            val exe = row.args.substringBefore(' ').substringAfterLast('/')
            exe !in SHELL_TOOLS && !row.args.contains(ownPackage) && startedWithin(row.stime, atEpochMs) == true
        }
    }

    /** A Shizuku server (it names itself `shizuku_server`) that began within the window. */
    internal fun shizukuServerStarted(ps: String, atEpochMs: Long, @Suppress("UNUSED_PARAMETER") nowMs: Long): Boolean? {
        val all = rows(ps)
        if (all.isEmpty()) return null
        return all.any { it.args.contains("shizuku_server") && startedWithin(it.stime, atEpochMs) == true }
    }

    private val FOCUS = Regex("""mCurrentFocus=Window\{[^ ]+ u\d+ ([^ /}]+)""")

    /** `shade` for the notification shade (the Quick Settings tile), `pkg:<package>` for an app window, `na` when nothing says. */
    internal fun focusOf(dump: String): String {
        val line = dump.lineSequence().firstOrNull { it.contains("mCurrentFocus") } ?: return "na"
        if (line.contains("NotificationShade") || line.contains("StatusBar")) return "shade"
        val pkg = FOCUS.find(line)?.groupValues?.get(1) ?: return "na"
        return "pkg:$pkg"
    }
}
