/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.OwnAdbTraffic
import java.io.BufferedReader
import java.io.InputStream
import java.util.Calendar

/**
 * The recorder's probes around a change of Wireless debugging (BabApps #434, G04-A). It runs as the shell user, so it can read what the app
 * cannot: the system log, the other shell-uid processes and the focused window. It answers one short line of verdicts ([collect]); the app turns it
 * into evidence and attributes the change. Fixed commands, absolute paths, no `sh -c`; the one number on a command line is a timestamp formatted
 * here from a long.
 *
 * Formats are MEASURED on the OnePlus 9 Pro (OxygenOS, 2026-11-26, BabApps #434 step D1; captures in the review archive) except where a comment says
 * "unmeasured". A probe that finds nothing it recognises says "none" only when its read worked, and "na" when it did not: the app never takes "na" for "no".
 */
object WdEvidenceProbe {
    private const val WINDOW_MS = 15_000L
    private const val READ_CAP_MS = 1_500L
    private const val FOCUS_CAP_MS = 600L
    private const val TOTAL_CAP_MS = 3_000L

    /** [BoundedProcess] gives a killed process up to two 500 ms graces; a read is only started when its cap plus that still fits the total. */
    private const val GRACE_RESERVE_MS = 1_000L
    private const val MAX_CHARS = 400_000
    private const val WIRE = "v2"

    /** How a command is run and read: [BoundedProcess] in production, a fake in a test (so the bounds, exit codes and timeouts can be tested). */
    interface Runner {
        fun <T> run(command: Array<String>, capMs: Long, read: (InputStream) -> T): BoundedProcess.Outcome<T>
    }

    private val realRunner = object : Runner {
        override fun <T> run(command: Array<String>, capMs: Long, read: (InputStream) -> T): BoundedProcess.Outcome<T> = BoundedProcess.run(command, capMs, read)
    }

    /** A read result: the value, and whether the reader stopped on its own limit (then the output is partial). */
    private class Read<T>(val value: T, val truncated: Boolean)

    /**
     * The one-line answer for a change at [atEpochMs]. The whole call, graces included, stays inside [TOTAL_CAP_MS].
     *
     * Nothing a read could not finish is ever said as "none": a timeout, a non-zero exit, a thrown error or a read that stopped on its limit is "na"
     * (unknown). The FOCUS is read first: it is the cheapest read, and the safety rule rests on it (a third party counts only when the user is known
     * not to be at Settings).
     */
    fun collect(
        atEpochMs: Long, ownPackage: String, nowMs: Long = System.currentTimeMillis(),
        runner: Runner = realRunner, clock: () -> Long = System::nanoTime, sdkInt: Int = android.os.Build.VERSION.SDK_INT,
    ): String {
        val deadline = clock() + TOTAL_CAP_MS * 1_000_000L
        /** [mustExitCleanly]: a command read to its end must also have exited 0, or its output is not trusted. */
        fun <T> read(command: Array<String>, mustExitCleanly: Boolean, maxCapMs: Long = READ_CAP_MS, parse: (InputStream) -> Read<T>): T? {
            val cap = minOf(maxCapMs, (deadline - clock()) / 1_000_000L - GRACE_RESERVE_MS)
            if (cap <= 0) return null
            val outcome = try {
                runner.run(command, cap, parse)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt() // the caller's own cancellation still stands
                return null
            } catch (e: Exception) {
                return null
            }
            if (outcome.timedOut) return null
            val r = outcome.value ?: return null
            if (r.truncated) return null
            if (mustExitCleanly && outcome.exitCode != 0) return null
            return r.value
        }
        // Measured 80-116 ms on the OP9: a short cap here leaves the rest of the budget to the log, and a slow phone's focus read is "na" (asked about), never a guess.
        // `dumpsys window displays` (about a third of the full dump, BabApps #545 M5) holds all three lines on the OP9 (fixture). A ROM whose
        // `displays` answer lacks one of them gets ONE read of the full dump; a read that failed or timed out is unknown, not a reason to retry.
        var window = read(arrayOf("/system/bin/dumpsys", "window", "displays"), mustExitCleanly = false, maxCapMs = FOCUS_CAP_MS) { readFocusLines(it) }
        if (window != null && !hasFocusFields(window, sdkInt)) {
            WdEvidenceLog.displaysIncomplete()
            window = read(arrayOf("/system/bin/dumpsys", "window"), mustExitCleanly = false, maxCapMs = FOCUS_CAP_MS) { readFocusLines(it) }
        }
        // adbd logs to the MAIN buffer only; AdbDebuggingManager to the system buffer. Filtered by tag, then by time here.
        val log = read(arrayOf("/system/bin/logcat", "-b", "main", "-b", "system", "-d", "-T", epochArg(atEpochMs - WINDOW_MS), "-s", "AdbDebuggingManager:*", "adbd:*"), mustExitCleanly = true) { readLines(it) }
            ?.let { inWindow(it, atEpochMs, nowMs) }
        val ps = read(arrayOf("/system/bin/ps", "-A", "-o", "USER,PID,STIME,ARGS"), mustExitCleanly = true) { readAll(it) }
        return listOf(
            WIRE,
            "adbmgr=${log?.let { if (networkChangeLogged(it.map { l -> l.second })) "net" else "none" } ?: "na"}",
            "conn=${log?.let { encodeEvents(tlsConnects(it)) } ?: "na"}",
            "cmd=${log?.let { encodeEvents(wifiCommands(it)) } ?: "na"}",
            "proc=${ps?.let { foreignShellProcessStarted(it, atEpochMs, ownPackage)?.let { v -> if (v) "foreign" else "none" } } ?: "na"}",
            "shizuku=${ps?.let { shizukuServerStarted(it, atEpochMs)?.let { v -> if (v) "changed" else "none" } } ?: "na"}",
            "focus=${window?.let { focusOf(it) } ?: "na"}",
        ).joinToString(";")
    }

    /** logcat accepts `-T <seconds>.<millis>` since the epoch (📐 unmeasured: the OP9 captures were read whole). Only digits and a dot reach the command line. */
    internal fun epochArg(epochMs: Long): String {
        val ms = maxOf(0L, epochMs)
        return "${ms / 1000}.${(ms % 1000).toString().padStart(3, '0')}"
    }

    // ---- bounded readers: stop at what is needed, filter in code ----

    private fun readAll(stream: InputStream): Read<String> {
        val text = stream.bufferedReader().readText()
        return Read(text.take(MAX_CHARS), truncated = text.length > MAX_CHARS)
    }

    /** The log lines. Stopping on [MAX_CHARS] makes the read partial ([Read.truncated]): partial is unknown, never "nothing seen". */
    private fun readLines(stream: InputStream): Read<List<String>> {
        val out = ArrayList<String>()
        var chars = 0
        val r: BufferedReader = stream.bufferedReader()
        while (chars < MAX_CHARS) {
            val line = r.readLine() ?: return Read(out, truncated = false)
            chars += line.length + 1
            if (line.contains("adbd") || line.contains("AdbDebuggingManager")) out += line
        }
        return Read(out, truncated = true) // the limit ended the loop: the log may hold more, so this is partial
    }

    /**
     * The fields [focusOf] needs are all in [lines]. Android 10-11 print no `isKeyguardShowing=` at all (AOSP DisplayPolicy before 12), so on SDK < 31 it is not
     * required: asking the full dump for a line the ROM never prints would cost a second dump for the same "na".
     */
    internal fun hasFocusFields(lines: String, sdkInt: Int = android.os.Build.VERSION.SDK_INT): Boolean =
        lines.contains("mCurrentFocus=") && lines.contains("mAwake=") && (sdkInt < KEYGUARD_LINE_SDK || lines.contains("isKeyguardShowing="))

    private const val KEYGUARD_LINE_SDK = 31
    private val DISPLAY_BLOCK = Regex("""^\s*Display: mDisplayId=(\d+)""")

    /**
     * `dumpsys window` is long; only three lines matter, and the read ends as soon as all three are seen. A dump that ends or hits the limit without
     * all three still answers with the lines it found: [focusOf] says "na" when a line it needs is missing. Lines inside a `Display: mDisplayId=N` block
     * count only for the default display 0 (a virtual display, cast or recorder, always says awake); lines outside any display block count as before.
     */
    private fun readFocusLines(stream: InputStream): Read<String> {
        val keep = ArrayList<String>()
        var chars = 0
        var sawFocus = false; var sawAwake = false; var sawKeyguard = false
        val r = stream.bufferedReader()
        var display: Int? = null
        while (chars < MAX_CHARS * 4 && !(sawFocus && sawAwake && sawKeyguard)) {
            val line = r.readLine() ?: break
            chars += line.length + 1
            if (line.startsWith("WINDOW MANAGER ")) display = null
            DISPLAY_BLOCK.find(line)?.let { display = it.groupValues[1].toIntOrNull() }
            if (display != null && display != 0) continue
            if (!sawFocus && line.contains("mCurrentFocus=")) { sawFocus = true; keep += line }
            if (!sawAwake && line.contains("mAwake=")) { sawAwake = true; keep += line }
            if (!sawKeyguard && line.contains("isKeyguardShowing=")) { sawKeyguard = true; keep += line }
        }
        return Read(keep.joinToString("\n"), truncated = false)
    }

    // ---- log lines with their time ----

    private val STAMP = Regex("""^(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d{3})""")

    /** The epoch of a threadtime line (`MM-DD HH:MM:SS.mmm ...`, no year): the year nearest [aroundMs]. Null when it has no stamp. */
    internal fun lineEpoch(line: String, aroundMs: Long): Long? {
        val m = STAMP.find(line) ?: return null
        val (mo, d, h, mi, s, ms) = m.destructured
        val cal = Calendar.getInstance().apply { timeInMillis = aroundMs }
        val year = cal.get(Calendar.YEAR)
        fun at(y: Int) = Calendar.getInstance().apply { clear(); set(y, mo.toInt() - 1, d.toInt(), h.toInt(), mi.toInt(), s.toInt()); set(Calendar.MILLISECOND, ms.toInt()) }.timeInMillis
        return listOf(at(year - 1), at(year), at(year + 1)).minByOrNull { kotlin.math.abs(it - aroundMs) }
    }

    /** The lines within [WINDOW_MS] of [atEpochMs], each with its epoch; a line with no readable time is dropped. */
    internal fun inWindow(lines: List<String>, atEpochMs: Long, nowMs: Long): List<Pair<Long, String>> =
        lines.mapNotNull { l -> lineEpoch(l, atEpochMs)?.let { it to l } }.filter { kotlin.math.abs(it.first - atEpochMs) <= WINDOW_MS }

    // ---- the system log (MEASURED strings) ----

    /**
     * The only measured network-change line: `I AdbDebuggingManager: Network disconnected. Disabling adbwifi.` (Wi-Fi dropped with Wireless debugging on).
     * `Detected wifi network change` is AOSP's own wording and 📐 unmeasured. A key message ("Received WIFI TLS disconnect key message: <key>", measured when
     * the switch is turned off with a TLS client connected) is NOT a network change, and neither is a bare "Read failed with count -1".
     */
    private val NETWORK_CHANGE = Regex("""AdbDebuggingManager\s{0,8}:\s{0,8}(?:Network disconnected\. Disabling adbwifi|Detected wifi network change)""")

    internal fun networkChangeLogged(lines: List<String>): Boolean =
        lines.any { !it.contains("key message") && NETWORK_CHANGE.containsMatchIn(it) }

    private val KEY_CONNECTED = Regex("""AdbDebuggingManager\s*:\s*Received WIFI TLS connected key message:\s*(\S+)""")
    private val SECURE_CONNECT = Regex("""adbd\s*:\s*adbd_wifi_secure_connect: connected host-""")
    private val NEW_TLS = Regex("""adbd\s*:\s*New TLS connection \[fd=""")

    /**
     * A TLS client connecting, as (hash of its key word or "-" when the line has none, epoch seconds). Measured forms: the system's connected key message,
     * and adbd's `adbd_wifi_secure_connect: connected host-N` and `New TLS connection [fd=N]`. "Starting/Stopping TLS service", "ADB wifi device
     * disconnected", "Initializing adbwifi TlsConnection", the _adb-tls-connect._tcp registrations and the disconnect key message are NOT connects.
     */
    internal fun tlsConnects(lines: List<Pair<Long, String>>): List<Pair<String, Long>> = lines.mapNotNull { (at, l) ->
        when {
            KEY_CONNECTED.containsMatchIn(l) -> OwnAdbTraffic.hashOf(KEY_CONNECTED.find(l)!!.groupValues[1]) to at / 1000
            SECURE_CONNECT.containsMatchIn(l) || NEW_TLS.containsMatchIn(l) -> "-" to at / 1000
            else -> null
        }
    }

    private val SERVICE_REQUESTED = Regex("""adbd\s*:\s*adbd service requested '(.*)'""")

    /** What a command that touches Wireless debugging or Wi-Fi switches. */
    private val WIFI_COMMAND = Regex("""adb_wifi_enabled|svc wifi|cmd wifi""")

    /**
     * The strongest foreign evidence (measured): `adbd service requested '<cmd>'` in the MAIN buffer. Only commands that touch `adb_wifi_enabled`, `svc wifi`
     * or `cmd wifi` count, as (hash of the command text, epoch seconds); the app drops the ones it sent itself.
     */
    internal fun wifiCommands(lines: List<Pair<Long, String>>): List<Pair<String, Long>> = lines.mapNotNull { (at, l) ->
        val dest = SERVICE_REQUESTED.find(l)?.groupValues?.get(1) ?: return@mapNotNull null
        val body = OwnAdbTraffic.bodyOf(dest)
        if (WIFI_COMMAND.containsMatchIn(body)) OwnAdbTraffic.hashOf(body) to at / 1000 else null
    }

    internal fun encodeEvents(events: List<Pair<String, Long>>): String =
        if (events.isEmpty()) "none" else events.take(8).joinToString(",") { "${it.first}@${it.second}" }

    // ---- processes (MEASURED: STIME is HH:MM:SS; a date form is unmeasured) ----

    /** adbd runs as shell; the Shizuku server is judged on its own field; the rest are our own helpers and the shell's tools. */
    private val NOT_A_TOOL = setOf(
        "adbd", "shizuku_server", "ps", "sh", "logcat", "cmd", "dumpsys", "settings", "grep", "sed", "head", "tail", "toybox", "toolbox", "awk",
        "getprop", "setprop", "pgrep", "pidof", "pkill",
    )

    private class Row(val user: String, val stime: String, val args: String)

    private fun rows(ps: String): List<Row> = ps.lineSequence().drop(1).mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"), limit = 4)
        if (parts.size < 4) null else Row(parts[0], parts[2], parts[3])
    }.toList()

    /** Seconds since local midnight from a toybox STIME of `HH:MM:SS`; null for any other form (a date form is unmeasured). */
    internal fun secondsOfDay(stime: String): Int? {
        val m = Regex("""^(\d{1,2}):(\d{2}):(\d{2})$""").find(stime) ?: return null
        val (h, mi, s) = m.destructured
        return h.toInt() * 3600 + mi.toInt() * 60 + s.toInt()
    }

    private fun secondsOfDayAt(epochMs: Long): Int {
        val c = Calendar.getInstance().apply { timeInMillis = epochMs }
        return c.get(Calendar.HOUR_OF_DAY) * 3600 + c.get(Calendar.MINUTE) * 60 + c.get(Calendar.SECOND)
    }

    private fun startedWithin(stime: String, atEpochMs: Long): Boolean? {
        val started = secondsOfDay(stime) ?: return null
        val at = secondsOfDayAt(atEpochMs)
        val diff = minOf(Math.floorMod(started - at, 86_400), Math.floorMod(at - started, 86_400))
        return diff <= WINDOW_MS / 1000
    }

    /**
     * True when a shell-uid process that is not ours and not one of the shell's own tools began within the window; false when none did; null when no
     * shell process shows a time of day.
     */
    internal fun foreignShellProcessStarted(ps: String, atEpochMs: Long, ownPackage: String): Boolean? {
        val shellRows = rows(ps).filter { it.user == "shell" }
        if (shellRows.isEmpty() || shellRows.none { secondsOfDay(it.stime) != null }) return null
        return shellRows.any { row ->
            val exe = row.args.substringBefore(' ').substringAfterLast('/')
            exe !in NOT_A_TOOL && !row.args.contains(ownPackage) && startedWithin(row.stime, atEpochMs) == true
        }
    }

    /** A Shizuku server (it names itself `shizuku_server`) that began within the window. Null when the list has no rows. */
    internal fun shizukuServerStarted(ps: String, atEpochMs: Long): Boolean? {
        val all = rows(ps)
        if (all.isEmpty()) return null
        return all.any { it.args.contains("shizuku_server") && startedWithin(it.stime, atEpochMs) == true }
    }

    // ---- the focused window (MEASURED when locked or asleep; shade-open and Developer options while unlocked are unmeasured) ----

    private val FOCUS = Regex("""mCurrentFocus=Window\{[^ ]+ u\d+ ([^ /}]+)""")

    /**
     * `asleep` when `mAwake=false`, `locked` when `isKeyguardShowing=true` (a locked or asleep phone's focus is the NotificationShade, which is the lock
     * screen and says nothing about the user), `shade` for the shade only when awake and unlocked (📐 unmeasured), `pkg:<package>` for an app window,
     * `na` when nothing says.
     */
    internal fun focusOf(dump: String): String {
        val lines = dump.lines()
        if (lines.any { Regex("""mAwake=false""").containsMatchIn(it) }) return "asleep"
        if (lines.any { it.contains("isKeyguardShowing=true") }) return "locked"
        // Awake and unlocked is only said when the dump SAYS both; a dump without those lines cannot tell a locked phone from an open one.
        if (lines.none { it.contains("mAwake=true") } || lines.none { it.contains("isKeyguardShowing=false") }) return "na"
        val line = lines.firstOrNull { it.contains("mCurrentFocus") } ?: return "na"
        if (line.contains("NotificationShade") || line.contains("StatusBar")) return "shade"
        val pkg = FOCUS.find(line)?.groupValues?.get(1) ?: return "na"
        return "pkg:$pkg"
    }

}
