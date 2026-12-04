/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.server.RecorderProcessFilter

/**
 * How many privileged recorder processes are alive, from `ps`.
 *
 * Exactly one is correct. More than one means a previous daemon did not die when it was told to, and
 * a daemon that is still alive is still holding whatever it held — including a microphone, which no
 * ledger of ours can see because the ledger lives inside the process that is talking to us, not
 * inside the orphan.
 *
 * **Why this cannot be inferred from the log.** `RecorderServiceImpl` clears its siblings with
 * `Process.killProcess(pid)`, which returns void, throws nothing when the signal cannot be delivered,
 * and never checks that the victim actually went away. So "Clearing 3 other recorder process(es)" is
 * printed whether three processes died or none did. On the reporting device's log of 2026-09-01 the
 * same pid appeared in three consecutive clearing rounds inside 20 ms, which is what a process that
 * survived being killed looks like.
 */
object RecorderProcessReport {

    /** One live process, as `ps` reported it. */
    data class Proc(val user: String, val pid: String, val args: String)

    /**
     * Parses `ps -A -o USER,PID,ARGS` output down to the recorder processes.
     *
     * Matching is on the command line rather than the user, because a recorder can be hosted by the
     * shell user or by Shizuku, and both are worth counting.
     */
    fun parse(psOutput: String): List<Proc> =
        psOutput.lineSequence()
            .map { it.trim() }
            .mapNotNull { line ->
                val parts = line.split(Regex("\\s+"), limit = 3)
                if (parts.size < 3) null else Proc(parts[0], parts[1], parts[2])
            }
            .filter { isRecorderArgs(it.args) }
            .toList()

    /**
     * A recorder host is judged by its argv[0] (what `ps` prints first in ARGS), through the same
     * [RecorderProcessFilter] the daemon's own clearing step uses (its SHAPE only: the report prints, it never kills; whose it is
     * is [shownName]'s call, by [RecorderProcessFilter.classify]): `app_process` (our daemon, a scrcpy
     * server) or `<package>:recorder` (the Shizuku-hosted one, BabApps #417: the old `app_process`
     * substring match never saw it, so every Shizuku user read "None running"). The app's own process
     * (`com.baba.callvault`), a launcher shell and a grep that merely mention these are not hosts.
     */
    private fun isRecorderArgs(args: String): Boolean {
        val argv0 = args.trim().substringBefore(' ')
        return argv0.isNotEmpty() && RecorderProcessFilter.looksLikeRecorder(argv0)
    }

    private const val OUR_PACKAGE = com.baba.callvault.BuildConfig.APPLICATION_ID

    /**
     * Command base names the report may print (G12-B, design §3.9): a WHOLE base name from this list, else `[other]`.
     * Arguments never: they carry other tools' paths and options.
     */
    private val KNOWN_NAMES = setOf(
        "app_process", "app_process64", "adbd", "shizuku_server", "sh", "logcat", "dumpsys", "system_server",
        OUR_PACKAGE, "$OUR_PACKAGE:recorder", "$OUR_PACKAGE:drive",
    )

    /** The scrcpy server's fixed main class (RecorderSession launches it as our recorder's capture child). */
    private const val SCRCPY_MAIN_CLASS = "com.genymobile.scrcpy.Server"

    /** How CallVault runs scrcpy (ScrcpyConfig.buildServerArgs): audio only, no video, no control. */
    private val SCRCPY_AUDIO_ONLY = listOf("video=false", "audio=true", "control=false")

    /**
     * [args]' command as the report shows it: its base name when it is in the known list, `[other]` otherwise. An
     * `app_process` is CallVault's when its arguments name our package (the recorder), or when it is the scrcpy server
     * run the way our recorder runs it (audio only, no video, no control) under the shell or root user, the uids our
     * recorder runs as: RecorderSession's capture child, which a leftover keeps holding the microphone with. Any other
     * `app_process` is not CallVault's. Arguments are tested, never printed.
     */
    fun shownName(args: String, user: String? = null, recorderRunning: Boolean? = null): String {
        val argv = args.trim().split(' ').filter { it.isNotEmpty() }
        val base = argv.firstOrNull()?.substringAfterLast('/') ?: return "[other]"
        if (base !in KNOWN_NAMES) return "[other]"
        // Our process names given as a path are a copy or a decoy, never our recorder (the real one's name is not a path).
        if (!base.startsWith("app_process")) return if (base.startsWith(OUR_PACKAGE) && argv[0].contains('/')) "$base (started from a path, not CallVault's)" else base
        val rest = argv.drop(1)
        // W3-G13 §4.1: ours by the same rule the clearing step uses (exact name, or the daemon class not run from another install).
        if (RecorderProcessFilter.classify(argv.joinToString("\u0000"), OUR_PACKAGE) == RecorderProcessFilter.Class.OURS) return "$base (CallVault's recorder)"
        val privileged = user == null || user == "shell" || user == "root" || user == "2000" || user == "0"
        if (SCRCPY_MAIN_CLASS in rest && SCRCPY_AUDIO_ONLY.all { it in rest } && privileged) {
            // Round 3: told by its arguments (the jar path is not visible), so said as such; with no recorder of ours
            // running beside it, it is most likely our leftover, still holding the microphone.
            return if (recorderRunning == false) "$base (likely CallVault's: an audio-only scrcpy while CallVault's recorder is not running)"
            else "$base (CallVault's recorder's scrcpy capture, by its arguments)"
        }
        return "$base (not CallVault's)"
    }

    /** One `ps -A -o USER,PID,ARGS` line as USER, PID and [shownName]; a line of another shape is `[other]`. */
    fun shownProcess(line: String): String {
        val parts = line.trim().split(Regex("\\s+"), limit = 3)
        return if (parts.size < 3) "[other]" else "${parts[0]} ${parts[1]} ${shownName(parts[2], parts[0])}"
    }

    /** The section as it appears in the report: the count is the finding, the list is the evidence. */
    fun render(psOutput: String?): String {
        if (psOutput.isNullOrBlank()) {
            return "Recorder processes: could not read `ps` — section unavailable."
        }
        val procs = parse(psOutput)
        return buildString {
            appendLine("--- Recorder processes ---")
            when (procs.size) {
                0 -> appendLine("None running. The daemon is not up.")
                1 -> appendLine("1 running, which is correct.")
                else -> appendLine(
                    "${procs.size} running — only ONE should be. A daemon that outlived its " +
                        "replacement still holds whatever it held, including the microphone, and " +
                        "nothing in CallVault's own logs can see inside it."
                )
            }
            val recorderRunning = procs.any { p -> p.args.split(' ').drop(1).any { it.startsWith(OUR_PACKAGE) } || p.args.trim().substringBefore(' ').endsWith(":recorder") }
            procs.forEach { appendLine("    ${it.user} ${it.pid} ${shownName(it.args, it.user, recorderRunning)}") }
        }
    }
}
