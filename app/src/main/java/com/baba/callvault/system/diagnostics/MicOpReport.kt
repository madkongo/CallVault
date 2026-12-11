/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

/**
 * What is actually holding the microphone, as the green dot defines it.
 *
 * The privacy indicator is driven by **app-ops**, not by the record-activity log. SystemUI's
 * `AppOpsControllerImpl.OPS_MIC` watches `OP_RECORD_AUDIO`, `OP_PHONE_CALL_MICROPHONE` and the
 * ambient/sandbox trigger ops. So the only direct evidence of a stuck indicator is a mic app-op that
 * was **started and never finished**.
 *
 * `dumpsys appops` marks exactly that with a `Running start at:` line inside the op's block; a
 * completed access instead carries `duration=+…`. That single distinction is the whole test, and it is
 * why this section exists alongside [RecordActivityReport] rather than inside it.
 *
 * **Why it is not enough to read `dumpsys audio`.** That section's record-activity ring cannot pair
 * events for system-only sources at all, and it silently evicts old events once full — so it can
 * report "nothing open" on a phone whose microphone is genuinely held, and "still open" on a phone
 * where nothing is. See the class docs on [RecordActivityReport] for the AOSP chain.
 *
 * **`RECORD_AUDIO_OUTPUT` is deliberately excluded.** That is the op a `REMOTE_SUBMIX` capture notes
 * (`ServiceUtilities::getOpForSource`), and SystemUI does not watch it — so it can never light the
 * dot. Reporting it here would recreate the exact confusion this class was written to end.
 */
object MicOpReport {

    private const val OUR_PACKAGE = com.baba.callvault.BuildConfig.APPLICATION_ID

    /** Android's own uid for the shell user; every privileged capture of ours is attributed to it. */
    const val SHELL_UID = "2000"

    /**
     * The ops SystemUI's indicator actually watches.
     *
     * Kept as names rather than numbers because that is what `dumpsys appops` prints, and the numeric
     * values are not stable API.
     */
    val MIC_OPS = setOf(
        "RECORD_AUDIO",
        "PHONE_CALL_MICROPHONE",
        "RECEIVE_AMBIENT_TRIGGER_AUDIO",
        "RECEIVE_SANDBOX_TRIGGER_AUDIO",
        "RECEIVE_EXPLICIT_USER_INTERACTION_AUDIO",
    )

    /** One microphone app-op that has been started and not finished. */
    data class HeldOp(val uid: String, val pack: String, val op: String, val startedAt: String) {
        val isShell: Boolean get() = uid == SHELL_UID

        override fun toString(): String = describe(RecorderUid.SHELL)

        /** One evidence line, attributed by [recorder] (§3.6). */
        fun describe(recorder: RecorderUid): String =
            // G12-B (design §3.9): pack named only when ours, android, com.android.shell or a known calling app.
            "uid=$uid pack=${ReportPackages.shown(pack, uid, OUR_PACKAGE)} op=$op running since $startedAt" +
                if (MicAttribution.isPrivileged(uid)) "   <-- ${MicAttribution.label(uid, recorder, SHELL_HOLDER)}" else ""
    }

    /**
     * The dump gives a running op no pid, so an op of uid 2000 cannot be tied to CallVault's recorder: it may be ours
     * or any other process running as the shell user. Said as exactly that, never as "CallVault's" for certain.
     */
    const val SHELL_HOLDER =
        "held by the shell user: CallVault's recorder or another shell/adb process (e.g. Termux, scrcpy)"

    /** The processes running as the shell user, from `ps -A -o USER,PID,ARGS`, so a reader can see what else could hold the op. */
    fun shellProcesses(psOutput: String?): String {
        val head = "--- Processes running as the shell user (who else could hold a shell-uid mic op) ---"
        if (psOutput.isNullOrBlank()) return "$head\nCould not read the process list."
        val shell = psOutput.lineSequence().map { it.trim() }
            .filter { it.startsWith("shell ") || it.startsWith("shell\t") }.toList()
        return buildString {
            appendLine(head)
            if (shell.isEmpty()) appendLine("None.") else shell.take(MAX_SHELL_PROCS).forEach { appendLine("    ${RecorderProcessReport.shownProcess(it)}") }
            if (shell.size > MAX_SHELL_PROCS) appendLine("    … ${shell.size - MAX_SHELL_PROCS} more")
        }.trimEnd()
    }

    private const val MAX_SHELL_PROCS = 40

    private val UID = Regex("""^\s*Uid ([^\s:]+):""")
    private val PACKAGE = Regex("""^\s*Package (\S+):""")
    private val OP = Regex("""^\s*([A-Z_]+) \(""")
    private val RUNNING = Regex("""^\s*Running start at:\s*(\S+)""")

    private val ANY_UID_LINE = Regex("""^\s*Uid [^\s:]+:""", RegexOption.MULTILINE)

    private val DUMP_HEADER = Regex("""^\s*Current AppOps Service state:""", RegexOption.MULTILINE)

    /**
     * True when [text] is an appops dump: it has the `Current AppOps Service state:` header, or at least one `Uid <n>:` block.
     * A valid `--op` dump of an op nobody has used prints the header and NO Uid block (measured on an OP9): that is a real
     * "nothing held". Error text ("Error: Unknown operation string", "Unknown option"), usage and blank are not dumps.
     */
    fun looksLikeAppOpsDump(text: String?): Boolean =
        !text.isNullOrBlank() && (DUMP_HEADER.containsMatchIn(text) || ANY_UID_LINE.containsMatchIn(text))

    /**
     * [heldMicOps], or null (UNKNOWN) when [dumpsysAppops] is not an appops dump at all (null, blank, "Unknown option", an error).
     * An empty list means a real dump with no running mic op; never confuse the two.
     */
    fun heldMicOpsOrNull(dumpsysAppops: String?): List<HeldOp>? =
        if (looksLikeAppOpsDump(dumpsysAppops)) heldMicOps(dumpsysAppops!!) else null

    /**
     * Every microphone op currently running, in dump order.
     *
     * Parsed as a small state machine over the indented dump rather than with one big regex: the
     * uid, the package and the op each live on their own line above the `Running start at:` that
     * matters, and only the innermost of them changes per entry.
     */
    fun heldMicOps(dumpsysAppops: String): List<HeldOp> {
        val held = mutableListOf<HeldOp>()
        var uid = "?"
        var pack = "?"
        var op: String? = null
        for (line in dumpsysAppops.lineSequence()) {
            UID.find(line)?.let { uid = it.groupValues[1]; pack = "?"; op = null; return@let }
            PACKAGE.find(line)?.let { pack = it.groupValues[1]; op = null; return@let }
            OP.find(line)?.let { op = it.groupValues[1] }
            RUNNING.find(line)?.let { m ->
                val current = op
                if (current != null && current in MIC_OPS) {
                    held += HeldOp(uid, pack, current, m.groupValues[1])
                }
            }
        }
        return held
    }

    /**
     * The section as it appears in the report: a verdict first, then the evidence. [recorder] is who CallVault's recorder
     * runs as (§3.6); "another app" is said only for an op of a uid that is neither root nor the shell user.
     */
    fun render(dumpsysAppops: String?, recorder: RecorderUid = RecorderUid.SHELL, readsCallMic: Boolean = true): String {
        if (!looksLikeAppOpsDump(dumpsysAppops)) {
            return "--- Microphone app-op (what the green dot actually follows) ---\n" +
                "Could not read `dumpsys appops` — section unavailable."
        }
        val held = heldMicOpsOrNull(dumpsysAppops).orEmpty()
        return buildString {
            appendLine("--- Microphone app-op (what the green dot actually follows) ---")
            if (held.isEmpty()) {
                appendLine(
                    "No microphone app-op is running among those read here (" +
                        (if (readsCallMic) "RECORD_AUDIO and PHONE_CALL_MICROPHONE" else "RECORD_AUDIO only; PHONE_CALL_MICROPHONE could not be read") +
                        "), so the green dot should be off unless another microphone op (hotword or sound-trigger) holds it."
                )
            } else {
                val anyPrivileged = held.any { MicAttribution.isPrivileged(it.uid) }
                appendLine(
                    "MICROPHONE HELD: ${held.size} running mic app-op(s); " +
                        RecordActivityReport.verdict(held.map { it.uid }, recorder, SHELL_HOLDER) +
                        (if (anyPrivileged) " A running op carries no pid, so this cannot say which process; see the " +
                            "shell-user process list below." else "") +
                        " A mic app-op is what puts the green microphone dot on screen."
                )
            }
            held.forEach { appendLine("    ${it.describe(recorder)}") }
        }
    }
}
