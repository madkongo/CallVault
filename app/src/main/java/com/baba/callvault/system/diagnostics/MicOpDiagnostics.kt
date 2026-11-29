/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import android.media.AudioManager
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.BringUpProcessLines
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.MicHealLines

/**
 * Always-on evidence for BabApps #95 (a shell microphone op that stays running after a capture was invalidated at its
 * start): at a few named moments of a handoff capture, one line in the transport timeline (written whether or not debug
 * logging is on, so it is in every debug report) with the three things that decide which explanation is true:
 *  - the shell RECORD_AUDIO op: running or not, and since when (from `dumpsys appops`),
 *  - the processes running as the shell user, with parent and start time (what else could hold the op, who launched
 *    whom, which one is the recorder host),
 *  - the audio mode.
 *
 * Small and off the call path: it runs on its own low-priority thread, reads through the recorder host (two bounded
 * dumps), and never throws.
 */
object MicOpDiagnostics {

    private const val MAX_PROCESS_LINES = 30

    /** The shell's microphone app-ops as `dumpsys appops` names them: a closed set, so a line never prints an op of another name. */
    enum class MicOp { RECORD_AUDIO, PHONE_CALL_MICROPHONE, RECEIVE_AMBIENT_TRIGGER_AUDIO, RECEIVE_SANDBOX_TRIGGER_AUDIO, RECEIVE_EXPLICIT_USER_INTERACTION_AUDIO }

    /** Takes a snapshot on a background thread and writes it as `mic diag [label]: ...`. */
    fun snapshotAsync(context: Context, label: SafeLine) {
        val app = context.applicationContext
        Thread {
            runCatching {
                val service = RecorderConnection.service
                val appops = runCatching { service?.diagnosticDump("appops_mic", null) }.getOrNull()
                val ps = runCatching { service?.diagnosticDump("processes_times", null) }.getOrNull()
                val mode = runCatching { app.getSystemService(AudioManager::class.java)?.mode }.getOrNull()
                val snapshot: SafeLine = line(label, mode, appops, ps)
                TransportTimeline.event(app, snapshot)
            }
        }.apply { isDaemon = true; name = "cv-mic-diag"; priority = Thread.MIN_PRIORITY }.start()
    }

    /** [snapshotAsync] with the label as text, for the handoff receiver's callback until it moves: only its known labels are kept, any other reads `<other>`. */
    @LegacyAlwaysOnLine
    fun snapshotAsync(context: Context, label: String) = snapshotAsync(
        context,
        when {
            label == "capture open" -> SafeLine.of(MicHealLines.MICDIAG_LABEL_CAPTURE_OPEN)
            label == "track invalidated" -> SafeLine.of(MicHealLines.MICDIAG_LABEL_INVALIDATED)
            label == "2 s after the invalidated track's stop" -> SafeLine.of(MicHealLines.MICDIAG_LABEL_INVALIDATED_PLUS_2S)
            label.startsWith(STOPPED_LABEL_PREFIX) -> SafeLine.of(MicHealLines.MICDIAG_LABEL_INVALIDATED_STOPPED, Arg.flag(label.contains("accepted=true")))
            else -> SafeLine.of(AdbLines.WORD_OTHER)
        },
    )

    private val WHITESPACE = Regex("\\s+")
    private const val STOPPED_LABEL_PREFIX = "invalidated track stopped (accepted="

    /** The shell user's mic ops, from `dumpsys appops`: each op (a closed name) with how long it has been running. */
    fun shellOpsLine(appopsDump: String?): SafeLine {
        if (appopsDump.isNullOrBlank()) return SafeLine.of(MicHealLines.MICDIAG_OPS_UNREADABLE)
        val shell = MicOpReport.heldMicOps(appopsDump).filter { it.isShell }
        if (shell.isEmpty()) return SafeLine.of(MicHealLines.MICDIAG_OPS_NONE)
        return SafeLine.of(MicHealLines.MICDIAG_LIST, Arg.list(shell.map { Arg.line(opLine(it)) }, ListSep.COMMA))
    }

    private fun opLine(held: MicOpReport.HeldOp): SafeLine {
        val op = MicOp.entries.firstOrNull { it.name == held.op } ?: return SafeLine.of(AdbLines.WORD_OTHER)
        val ago = runningForMs(held.startedAt) ?: return SafeLine.of(MicHealLines.MICDIAG_OP_RUNNING_UNREAD, Arg.code(op))
        return SafeLine.of(MicHealLines.MICDIAG_OP_RUNNING, Arg.code(op), Arg.ms(ago))
    }

    private val RUNNING_FOR = Regex("""\+(?:(\d{1,4})d)?(?:(\d{1,4})h)?(?:(\d{1,4})m)?(?:(\d{1,4})s)?(?:(\d{1,4})ms)?""")
    private const val MS_PER_SECOND = 1_000L
    private const val MS_PER_MINUTE = 60 * MS_PER_SECOND
    private const val MS_PER_HOUR = 60 * MS_PER_MINUTE
    private const val MS_PER_DAY = 24 * MS_PER_HOUR

    /** `+1m41s110ms` (how `dumpsys appops` writes "running since") as milliseconds; null when it is not that shape. */
    internal fun runningForMs(startedAt: String): Long? {
        val m = RUNNING_FOR.matchEntire(startedAt) ?: return null
        fun part(i: Int) = m.groupValues[i].toLongOrNull() ?: 0L
        if (m.groupValues.drop(1).all { it.isEmpty() }) return null
        return part(1) * MS_PER_DAY + part(2) * MS_PER_HOUR + part(3) * MS_PER_MINUTE + part(4) * MS_PER_SECOND + part(5)
    }

    /** The shell-user processes of `ps -o USER,PID,PPID,STIME,ARGS`, capped: each row is the bring-up's typed row (a closed process name, never its arguments). */
    fun shellProcessesLine(psDump: String?): SafeLine {
        if (psDump.isNullOrBlank()) return SafeLine.of(MicHealLines.MICDIAG_PS_UNREADABLE)
        val rows = psDump.lineSequence().map { it.trim().replace(WHITESPACE, " ") }
            .filter { it.startsWith("shell ") }.toList()
        if (rows.isEmpty()) return SafeLine.of(MicHealLines.MICDIAG_PS_NONE)
        val shown = rows.take(MAX_PROCESS_LINES).map { Arg.line(BringUpProcessLines.row(it)) }
        val more = if (rows.size > MAX_PROCESS_LINES) listOf(Arg.line(SafeLine.of(MicHealLines.MICDIAG_PS_MORE, Arg.count(rows.size - MAX_PROCESS_LINES)))) else emptyList()
        return SafeLine.of(MicHealLines.MICDIAG_LIST, Arg.list(shown + more, ListSep.BAR))
    }

    /** Only the lines that name a CallVault recorder or its launcher, for the bring-up line. */
    fun recorderProcessLines(psDump: String?): String {
        if (psDump.isNullOrBlank()) return "process list unreadable"
        val lines = psDump.lineSequence().map { it.trim().replace(WHITESPACE, " ") }
            .filter { it.contains("callvault") || it.contains("app_process") || it.contains("setsid") }
            .map(::labelProcessColumns)
            .toList()
        return if (lines.isEmpty()) "no recorder-looking process" else lines.take(MAX_PROCESS_LINES).joinToString(" | ")
    }

    /**
     * `shell 12345 678 10:12:34 app_process -Djava...` (`ps -o USER,PID,PPID,STIME,ARGS`) as `shell pid=12345 ppid=678
     * stime=10:12:34 app_process -Djava...`. The columns are named so the always-on redactor, which hides digit runs that look
     * like a phone number, leaves the PID and parent PID alone: they are what a report reader needs. Only the ARGS part is
     * free text for the redactor. A line that does not have the four leading columns is returned as it came.
     */
    internal fun labelProcessColumns(line: String): String {
        val parts = line.split(' ', limit = 5)
        if (parts.size < 5 || parts[1].any { !it.isDigit() } || parts[2].any { !it.isDigit() }) return line
        return "${parts[0]} pid=${parts[1]} ppid=${parts[2]} stime=${parts[3]} ${parts[4]}"
    }

    /** The snapshot line: the label, the audio mode, the shell's mic ops and its processes. */
    fun line(label: SafeLine, audioMode: Int?, appopsDump: String?, psDump: String?): SafeLine = SafeLine.of(
        MicHealLines.MICDIAG_LINE, Arg.line(label),
        if (audioMode != null) Arg.count(audioMode) else Arg.line(SafeLine.of(MicHealLines.MICDIAG_MODE_UNKNOWN)),
        Arg.line(shellOpsLine(appopsDump)), Arg.line(shellProcessesLine(psDump)),
    )
}
