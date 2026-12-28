/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.server.DiagnosticDumps
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.health.AppStopHistory
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Collects the daemon's and the system's log lines for a bug report, over the privileged shell.
 *
 * **Why any of this is needed.** The recorder daemon is a separate shell-uid process; it cannot write
 * the app's log file, and its stdout is deliberately discarded (keeping that stream open let `adbd`
 * kill the child before it finished starting). Everything it says goes to logcat and nowhere else, so
 * a debug report built only from `app_debug.log` shows one side of the conversation. Issue #18 spent a
 * week there: the exported log was clean end to end because the failure lived in the half nobody
 * could see.
 *
 * The system's own lines are the larger half of the value. Our daemon could at best have said "I
 * captured N bytes"; `AudioFlinger` is where "your capture was silenced" is actually recorded.
 *
 * Everything here is best-effort. No shell, no permission, or an unreadable response means the report
 * is built without this half rather than not built at all.
 */
object SystemLogCollector {

    /** Filtered at the source (BabApps #543): never the full `dumpsys appops`, which freezes some phones for seconds. */
    private const val MIC_OPS_COMMAND = "dumpsys appops --op RECORD_AUDIO"
    private const val CALL_MIC_OPS_COMMAND = "dumpsys appops --op PHONE_CALL_MICROPHONE"

    private const val TAG = "CV:SystemLog"

    /** Filename of the collected slice, alongside the app's own report in the same folder. */
    private const val REPORT_NAME = "callvault_system_report.txt"

    /** Line and byte ceilings, so the attachment stays something a mail client will send. */
    private const val MAX_LINES = 4_000
    private const val MAX_BYTES = 1_024 * 1_024

    /**
     * Grows the logcat ring, remembering what it was.
     *
     * Called when debug logging is switched on. Idempotent: the previous size is only recorded when
     * nothing is stored yet, so enabling twice cannot overwrite the real value with the grown one and
     * leave the ring permanently large.
     */
    suspend fun onLoggingEnabled(context: Context) = withContext(Dispatchers.IO) {
        val prefs = AppPreferences(context)
        if (prefs.getLogcatRingPreviousKib() == null) {
            val current = LogcatRing.parseMainSizeKib(dump(context, "logcat_size", "logcat -g"))
            if (current == null) {
                // Unreadable. Grow anyway — a bigger ring is the point — but record nothing, so the
                // restore path leaves the buffer alone rather than shrinking it to a guess.
                AppLogger.w(TAG, "Could not read the logcat ring size; growing without a restore point")
            } else {
                prefs.setLogcatRingPreviousKib(current)
                AppLogger.i(TAG, "Logcat ring was ${current} KiB; growing to ${LogcatRing.TARGET_SIZE}")
            }
        }
        dump(context, "logcat_grow", LogcatRing.growCommand(), expectOutput = false)
        Unit
    }

    /** Puts the ring back. Does nothing when the original size was never successfully read. */
    suspend fun onLoggingDisabled(context: Context) = withContext(Dispatchers.IO) {
        val prefs = AppPreferences(context)
        val previous = prefs.getLogcatRingPreviousKib()
        if (previous == null) {
            AppLogger.i(TAG, "No recorded logcat ring size; leaving the buffer as it is")
            return@withContext
        }
        dump(context, "logcat_restore", LogcatRing.restoreCommand(previous), arg = "${previous}K", expectOutput = false)
        prefs.setLogcatRingPreviousKib(null)
        AppLogger.i(TAG, "Logcat ring restored to ${previous} KiB")
    }

    /**
     * Builds the filtered, redacted slice, or null only when it could not be written. A part that could not
     * be collected is named in the header rather than leaving the file out.
     *
     * Written into the same `cacheDir/logs/` the FileProvider already exposes — the only folder the
     * share sheet can read from.
     */
    suspend fun buildReport(context: Context): File? = withContext(Dispatchers.IO) {
        // What could not be collected, named in the header: a report must never lack a part silently.
        val gaps = mutableListOf<String>()
        if (RecorderConnection.service == null) gaps += "recorder not connected (system dumps came over the app's ADB link, if at all)"

        // Cut down to what is about us IN THE RECORDER, bounded under the binder's limit: the whole log no longer
        // fits through it, and the ADB fallback is refused in Shizuku mode (vivo, 2026-11-20: no main or system
        // log at all). A plain dump over the app's ADB shell — an older recorder, or none — is cut the same way here.
        val ours = ours(context)
        val log = dump(context, "logcat_ours", "logcat -b main -b system -d -v threadtime -v uid", arg = SystemLogFilter.encodeOurs(ours))
            ?.takeIf { it.isNotBlank() }
            ?.let { SystemLogFilter.parsePrefiltered(it) ?: SystemLogFilter.parsePrefiltered(SystemLogFilter.prefilter(it.lineSequence(), ours, Int.MAX_VALUE)) }
        if (log == null || log.read == 0) {
            AppLogger.w(TAG, "No logcat output; the system report will carry no main/system log")
            gaps += "main and system log (logcat gave nothing)"
        } else if (log.truncated > 0) {
            gaps += "${log.truncated} older log lines about CallVault (cut on the phone to fit the recorder link; newest kept)"
        }
        log?.partial?.let { gaps += "part of the main and system log ($it)" }
        // Read separately and bounded on the device: the crash buffer, the event log and every system line naming
        // us. It is what says WHY Android stopped us, and it still arrives when the whole-log dump above is too big
        // for the binder or empty (vivo Android 17, 2026-11-20). See DiagnosticDumps.lifecycleScript.
        // Cut to its newest characters in the recorder; a raw answer over the app's ADB shell is cut the same way here.
        val lifecycle = dump(context, "logcat_lifecycle", DiagnosticDumps.lifecycleScript("logcat"))
            ?.let { SystemLogFilter.parsePrefiltered(it) ?: SystemLogFilter.capNewest(it.lineSequence(), Int.MAX_VALUE) }
        if (lifecycle == null) gaps += "crash and event log (logcat gave nothing)"
        if (lifecycle != null && lifecycle.truncated > 0) {
            gaps += "${lifecycle.truncated} older crash and event lines (cut on the phone to fit the recorder link; newest kept)"
        }
        lifecycle?.partial?.let { gaps += "part of the crash and event log ($it)" }

        val merged = SystemLogFilter.mergeByTime(
            log?.lines.orEmpty(),
            lifecycle?.lines.orEmpty(),
        )
        val kept = SystemLogFilter.select(merged, ours)
        if (kept.isEmpty()) AppLogger.w(TAG, "Logcat held nothing about CallVault")
        val capped = SystemLogFilter.capToNewest(kept, MAX_LINES, MAX_BYTES)

        // Whether this phone's log is current at all. On the Honor BVL-N59 (2026-11-04) the dump held 121k lines and
        // every kept line was from the last boot, three days earlier — a log that stopped, or one that only keeps
        // what is not ours? This says which, without anyone reading 121k lines.
        val health = LogcatHealth.render(log?.read ?: 0, log?.oldest, log?.newest, dump(context, "logcat_size", "logcat -g"))
        // Every debugging/USB line in the whole log, not only the window around an event: what switched USB
        // debugging off is the open question on Honor. Ours, the debugging services', and lines naming a switch.
        val usbLines = LogcatHealth.debuggingLines(log?.lines.orEmpty(), ours)

        // Android's own record of who is holding a microphone. Collected separately from logcat
        // because it answers a question logcat cannot: a capture leaked by a process that has since
        // died, or by a leftover scrcpy server, leaves no log line anywhere — but it is still listed
        // here, and it is still lighting the green dot on the user's screen.
        // Who the recorder runs as, read ONCE for this report (§3.6): a capture of uid 0 or 2000 is attributed by it.
        val recorderUid = RecorderUid.read(RecorderConnection.service)
        val audioDump = dump(context, "dumpsys_audio", "dumpsys audio")
        if (audioDump == null) gaps += "microphone activity (dumpsys audio gave nothing)"
        val micActivity = RecordActivityReport.render(audioDump, recorderUid)

        // The app-op that actually drives the green dot. Collected because the section above CANNOT
        // answer the question it looks like it answers: its ring log cannot pair system-only sources
        // at all, and it evicts old events once full. `dumpsys appops` marks a started-and-unfinished
        // mic op with `Running start at:`, which is the only direct evidence of a stuck indicator —
        // and the user cannot be asked to run it by hand.
        // Filtered at the source (BabApps #543, GitHub #97): `dumpsys appops --op RECORD_AUDIO`. The full dump is megabytes on a
        // well-used phone and, worse, holds AppOpsService's global lock for seconds (touch and TalkBack froze on a Samsung S10+),
        // so it is never asked for, not even as a fallback. An answer that is not an appops dump counts as nothing read.
        val opsDump = dump(context, "appops_mic", MIC_OPS_COMMAND)?.takeIf { MicOpReport.looksLikeAppOpsDump(it) }
        if (opsDump == null) gaps += "microphone app-op (the filtered appops read gave nothing)"
        // A separate, equally filtered read of the op Telecom holds during a carrier call; the heal itself reads RECORD_AUDIO only.
        val callMicDump = dump(context, "appops_call_mic", CALL_MIC_OPS_COMMAND)?.takeIf { MicOpReport.looksLikeAppOpsDump(it) }
        if (callMicDump == null) gaps += "call microphone app-op (the filtered appops read gave nothing)"
        val micOps = MicOpReport.render(listOfNotNull(opsDump, callMicDump).joinToString("\n").ifEmpty { null }, recorderUid, readsCallMic = callMicDump != null)

        // How many privileged recorders are alive. Paired with the section above on purpose: an open
        // capture plus more than one recorder process names an orphan that outlived its replacement,
        // which is the one arrangement neither the app's log nor the live daemon's ledger can show.
        val psOutput = dump(context, "processes", "ps -A -o USER,PID,ARGS")
        if (psOutput == null) gaps += "process list (ps gave nothing)"
        val recorders = RecorderProcessReport.render(psOutput)
        // Next to the mic op: a running op carries no pid, so this list is how a reader sees what else runs as shell.
        val shellProcs = MicOpReport.shellProcesses(psOutput)
        // Which lines are ours (§3.9): by uid, or by our tag AND a pid of ours in this same `ps` when the column is missing.
        // DebugFaults.current() never throws (its property read is caught inside); always NONE in a release build.
        val stripUid = DebugFaults.current().has(DebugFaults.Fault.REPORT_STRIP_UID)
        val ourPids = LogUid.ourPids(psOutput, context.packageName)
        val oursBy = oursBy(capped.map { if (stripUid) SystemLogFilter.stripUidColumn(it) else it }, context.applicationInfo.uid, ourPids)
        // Every line that is not ours becomes known fields or a skeleton (§3.9); ours keep their text, redacted.
        val vocabulary = FrameworkVocabulary.load(context)
        val render = SystemLineRender(
            LineSkeleton(vocabulary.words, ReportPackages.kept(context.packageName)),
            AppLogger::redactForReport, context.applicationInfo.uid, ourPids, stripUid,
        )
        val logOut = render.render(capped, merged)
        val usbOut = render.render(usbLines, log?.lines.orEmpty())
        val vocabularyLine = if (vocabulary.bundled) "framework vocabulary: ${vocabulary.words.size} words" else
            "framework vocabulary: not in this build, so every word outside a template is a placeholder"

        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        val out = File(dir, REPORT_NAME)
        runCatching {
            out.writeText(buildString {
                appendLine(header(rawLines = log?.read ?: 0, kept = kept.size, attached = capped.size, gaps = gaps, callingApps = installedCallingApps(context)))
                appendLine(oursBy)
                appendLine(logOut.header)
                appendLine(vocabularyLine)
                appendLine(micActivity)
                appendLine(micOps)
                appendLine(recorders)
                appendLine(shellProcs)
                appendLine(health)
                appendLine("--- Debugging and USB lines in the whole log (newest ${LogcatHealth.MAX_DEBUG_LINES}) ---")
                if (usbLines.isEmpty()) appendLine("None.") else usbOut.lines.forEach { appendLine(it) }
                appendLine("-----------------------------------------------------------------------------------------")
                logOut.lines.forEach { appendLine(it) }
            })
        }.onFailure {
            AppLogger.w(TAG, "Could not write the system report: ${it.message}")
            return@withContext null
        }
        AppLogger.i(TAG, "System report: ${capped.size} lines kept of ${kept.size} whitelisted; missing: ${gaps.size}")
        out
    }

    /** The known calling apps installed on this phone, for the opening paragraph (§3.9): named only when known. */
    private fun installedCallingApps(context: Context): List<String> = ReportPackages.KNOWN_CALLING_APPS.filter { pkg ->
        try {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            false
        } catch (e: RuntimeException) {
            AppLogger.w(TAG, "Could not check whether a calling app is installed: ${e.javaClass.simpleName}")
            false
        }
    }.sorted()

    /**
     * The `ours by:` line (G12-B, design §3.9): which guarantee decided the lines kept as CallVault's, so a reader knows.
     * `uid` when every line carried the uid column, `tag+process (uid not available)` when none did (an older recorder, a
     * ROM without the column), both with counts when mixed.
     */
    internal fun oursBy(lines: List<String>, appUid: Int, ourPids: Set<Int>): String {
        var byUid = 0
        var byTag = 0
        var ours = 0
        for (line in lines) {
            val p = SystemLogFilter.partsOf(line) ?: continue
            val (isOurs, by) = LogUid.isOurs(p.tag, p.pid, p.uid, appUid, ourPids)
            if (by == LogUid.By.UID) byUid++ else byTag++
            if (isOurs) ours++
        }
        // Round 2 (review L5): said as what was read, so a short name such as `radio` (read as its uid) is not mistaken for a gap.
        val how = when {
            byTag == 0 -> "each line's uid (a number, or a short system name such as radio read as its uid)"
            byUid == 0 -> "tag+process (the log has no uid column)"
            else -> "each line's uid ($byUid lines), tag+process where the line has no readable uid ($byTag lines)"
        }
        return "ours by: $how; $ours of ${byUid + byTag} lines are CallVault's"
    }

    /**
     * States what was collected and what was left out, at the top of the file.
     *
     * The user is about to attach this to a public issue, so the file should say plainly what is in
     * it rather than requiring them to read every line to find out.
     */
    internal fun header(rawLines: Int, kept: Int, attached: Int, gaps: List<String>, callingApps: List<String>): String = """
        |CallVault system log report
        |
        |This file contains logcat lines from CallVault (app and background helper), from the
        |Android audio, security and process-lifecycle services, and Android's own lines that name
        |CallVault. CallVault's own lines keep their text, with numbers, names, addresses and paths
        |redacted. Every other line appears either as known fields or as a skeleton: Android's own
        |framework words are kept and every other word is replaced by a placeholder such as <word>,
        |<num> or <pkg>. Other applications' messages and names are not included, and a tag outside
        |Android's own fixed list shows as [tag]. The only apps named are CallVault, Android and the
        |calling apps it knows of that are installed: ${callingApps.ifEmpty { listOf("none") }.joinToString(", ")}.
        |A capitalised English word that Android itself logs can still be a private word in a given line.
        |
        |Scanned: $rawLines lines. Matched the filter: $kept. Attached (most recent): $attached.
        |${ReportGaps.line(gaps)}
        |-----------------------------------------------------------------------------------------
    """.trimMargin()

    /**
     * Who "us" is in the system log: the package, the app's uid, and the pids Android's exit record says were
     * ours, each for the two minutes before it ended — a process that crashed while starting wrote no CV line.
     */
    private fun ours(context: Context): SystemLogFilter.Ours {
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
        val windows = runCatching {
            AppStopHistory.exits(context).filter { it.pid > 0 }.mapNotNull { exit ->
                SystemLogFilter.logClockMillis(stamp.format(Date(exit.atMillis)))?.let {
                    SystemLogFilter.PidWindow(exit.pid, it - EXIT_LEAD_MS, it + EXIT_TRAIL_MS)
                }
            }
        }.getOrDefault(emptyList())
        return SystemLogFilter.Ours(context.packageName, context.applicationInfo.uid, windows)
    }

    private const val EXIT_LEAD_MS = 120_000L
    private const val EXIT_TRAIL_MS = 5_000L

    /**
     * One shell command, output as text, or null on any failure. Never throws.
     *
     * Retries once through a fresh connection, mirroring [UsbDefaultConfig]: the embedded link
     * regularly fails the first read with "Stream closed" while the command itself still runs. That
     * bit us on the first device test — `logcat -G 8M` took effect and `logcat -g` returned nothing,
     * so the ring grew with no recorded size to restore it to.
     */
    /**
     * One diagnostic dump, preferring the daemon and falling back to the app's own ADB shell.
     *
     * **The daemon first, and this is the fix for a real failure.** Collecting these over ADB means
     * seven round-trips, each able to force a reconnect, behind the share screen's 45-second budget.
     * On a phone whose transport is unhealthy that budget runs out and the user silently receives
     * half a report — which cost a tester six rounds of pointless back-and-forth before we
     * reproduced it on our own OP12 by revoking WRITE_SECURE_SETTINGS.
     *
     * The daemon is already the shell user and already connected over binder, so it needs no
     * Wireless Debugging, no WRITE_SECURE_SETTINGS, no transport and no retries. It also works in
     * Shizuku mode, where the ADB path below deliberately refuses to run at all.
     *
     * @param key names a dump; the whitelist that turns it into a command lives in the daemon.
     * @param fallbackCommand the same dump as a shell command, for when no daemon is connected.
     */
    internal fun dump(
        context: Context,
        key: String,
        fallbackCommand: String,
        arg: String? = null,
        expectOutput: Boolean = true,
    ): String? {
        RecorderConnection.service?.let { service ->
            val out = runCatching { service.diagnosticDump(key, arg) }
                .onFailure { AppLogger.d(TAG, "daemon dump '$key' failed: ${it.message}") }
                .getOrNull()
            // Empty is a real answer for the commands that print nothing on success, so only fall
            // back when the daemon gave us nothing at all.
            if (out != null && (!expectOutput || out.isNotBlank())) return out
            AppLogger.d(TAG, "daemon dump '$key' gave nothing; falling back to the ADB shell")
        }
        return runShell(context, fallbackCommand, expectOutput)
    }

    private fun runShell(context: Context, command: String, expectOutput: Boolean = true): String? {
        // Shizuku mode has no embedded ADB connection, and driving one anyway does real damage: this
        // collector is the reason toggling the debug-logging setting switched **Wireless debugging on**
        // on a phone in Shizuku mode, which is a mode that must never touch it. Reported from the
        // device on 2026-08-25; the ring-size commands are diagnostics, so losing them there is a known
        // and much smaller cost than opening a network port behind the user's back.
        if (AppPreferences(context).getPrivilegedMode().needsShizuku) {
            AppLogger.i(TAG, "Shizuku mode: skipping '$command' — no embedded ADB, and WD must stay untouched")
            return null
        }
        return AdbShell.asAdbUser(context, "the log collector") { runShellInner(context, command, expectOutput) }
    }

    private fun runShellInner(context: Context, command: String, expectOutput: Boolean): String? {
        repeat(SHELL_ATTEMPTS) { attempt ->
            val connected =
                if (attempt == 0) AdbShell.ensureConnected(context) else AdbShell.forceReconnect(context)
            if (!connected) return@repeat
            val out = runCatching {
                AdbShell.openShell(context, command).use { s ->
                    s.openInputStream().use { readTolerantly(it) }
                }
            }.onFailure {
                AppLogger.d(TAG, "Shell attempt ${attempt + 1} failed ('$command'): ${it.message}")
            }.getOrNull()
            if (!out.isNullOrEmpty()) return out
        }
        // `logcat -G` prints nothing when it succeeds, so silence there is the normal case and not
        // worth a warning. Only a command we actually wanted an answer from is worth complaining about.
        if (expectOutput) AppLogger.w(TAG, "Shell command produced nothing after retry ('$command')")
        return null
    }

    private const val SHELL_ATTEMPTS = 2

    /**
     * Reads a stream to its end, keeping whatever arrived if it is closed underneath us.
     *
     * `readBytes()` throws "Stream closed" and discards everything already received, which is how
     * the first device test lost `logcat -g`'s answer entirely — the output had arrived, the stream
     * was torn down before EOF, and the exception threw the bytes away with it. Here a truncated
     * answer still beats no answer: the ring size is on the first line.
     */
    private fun readTolerantly(stream: java.io.InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(READ_CHUNK)
        runCatching {
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
        }
        return String(out.toByteArray())
    }

    private const val READ_CHUNK = 8 * 1024
}
