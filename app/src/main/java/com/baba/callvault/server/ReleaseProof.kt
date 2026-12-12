/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The proof that the old handoff input is really gone (G02-D2, design W5-G02-D2 r3.1 §3.6, M6). The proof reads the same state the
 * next step depends on: the input stays registered with the audio policy and with AudioFlinger until its track is destroyed, long
 * after `stop()` flipped the app-op (checklist G02D2-R3-H1).
 *
 * Positive proof only: a dump that cannot be read or parsed is UNPROVEN, never "gone".
 *  - **Audio policy** (`dumpsys media.audio_policy`): the line `Inputs (N):`, then exactly N numbered port descriptors; the `Session ID:` values
 *    inside those descriptors (their AudioRecord clients). `Session ID:` lines under Outputs are never read.
 *  - **AudioFlinger** (`dumpsys media.audio_flinger`): the `Global session refs:` table; the ids must be absent from its first column.
 */
internal object ReleaseProof {

    /** What the audio policy lists as inputs: the count its header declared, the descriptors found, and the session ids inside them. */
    class PolicyInputs(val declared: Int, val descriptors: Int, val sessions: Set<Int>) {
        val structureIsPositive: Boolean get() = declared == descriptors
    }

    private val INPUTS_HEADER = Regex("""^(\s*)Inputs \((\d+)\):\s*$""")
    private val DESCRIPTOR = Regex("""^(\s*)\d+\.\s+Port ID:""")
    private val SESSION = Regex("""Session ID:\s*(\d+)""")

    private val FLINGER_HEADER = Regex("""^\s*Global session refs:\s*$""")
    private val FLINGER_COLUMNS = Regex("""^\s*session\s+cnt\s+pid\s+uid\s+name\s*$""")
    private val FLINGER_ROW = Regex("""^\s*(\d+)\s+\d+\s+\d+\s+\d+\s+\S.*$""")

    /** The `Inputs (N):` block of an audio-policy dump, or null when the header is not there (UNPARSEABLE). */
    fun parseAudioPolicy(dump: String): PolicyInputs? {
        val lines = dump.lines()
        val at = lines.indexOfFirst { INPUTS_HEADER.matches(it) }
        if (at < 0) return null // Android 11 and 12 print another layout (`Inputs dump:`); resilient recording does not run there, and an unknown layout is UNPARSEABLE, never "free"
        val header = INPUTS_HEADER.matchEntire(lines[at])!!
        val headerIndent = header.groupValues[1].length
        val declared = header.groupValues[2].toIntOrNull() ?: return null
        var descriptorIndent = -1
        var descriptors = 0
        val sessions = HashSet<Int>()
        for (i in at + 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val indent = line.length - line.trimStart().length
            if (indent <= headerIndent) break // the next section: the block ends at the first line that is not indented under the header
            val d = DESCRIPTOR.find(line)
            if (d != null && (descriptorIndent < 0 || indent == descriptorIndent)) {
                descriptorIndent = indent
                descriptors++
            }
            SESSION.findAll(line).forEach { m -> m.groupValues[1].toIntOrNull()?.let { sessions += it } }
        }
        return PolicyInputs(declared, descriptors, sessions)
    }

    /** The first-column session ids of AudioFlinger's `Global session refs:` table, or null when the table is not recognisable. */
    fun parseFlingerRefs(dump: String): Set<Int>? {
        val lines = dump.lines()
        val at = lines.indexOfFirst { FLINGER_HEADER.matches(it) }
        if (at < 0 || at + 1 >= lines.size || !FLINGER_COLUMNS.matches(lines[at + 1])) return null
        val ids = HashSet<Int>()
        for (i in at + 2 until lines.size) {
            val row = FLINGER_ROW.matchEntire(lines[i]) ?: break
            ids += row.groupValues[1].toIntOrNull() ?: break
        }
        return ids
    }

    /**
     * Runs the proof for [sessions] until both dumps are positive and clean or [TOTAL_MS] is spent. Stops at once when [shouldStop]. [now] and [sleep] are
     * injected, so a test uses a fake clock.
     *
     * Without [readListed] both dumps are re-read every [PASS_GAP_MS] (the first form: about 20 dumps in 1.5 s). With it (BabApps #545 S1-M6) the first
     * pass takes the dumps; later passes only ask the binder whether the audio service still lists one of [sessions] as a live recording
     * (true = yes, null = could not say), and take the dumps again only when it does not, at most every [dumpGapMs], plus once on the last pass of the
     * budget. A binder answer never proves anything: Proven still needs a clean pair of dumps.
     */
    fun prove(
        sessions: Set<Int>,
        shouldStop: () -> Boolean,
        readPolicy: () -> String?,
        readFlinger: () -> String?,
        now: () -> Long,
        sleep: (Long) -> Unit,
        totalMs: Long = TOTAL_MS,
        passGapMs: Long = PASS_GAP_MS,
        readListed: (() -> Boolean?)? = null,
        dumpGapMs: Long = DUMP_GAP_MS,
    ): ProofResult {
        // With no id to look for there is nothing a pass could prove: unknown, never "gone".
        if (sessions.isEmpty()) return ProofResult.Unproven(ProofCode.UNPARSEABLE)
        val deadline = now() + totalMs
        var last = ProofCode.READ_TIMEOUT
        var lastDumpAt = Long.MIN_VALUE
        while (true) {
            if (shouldStop()) return ProofResult.Unproven(last)
            val t = now()
            val finalPass = t + passGapMs >= deadline
            val dumpNow = readListed == null || lastDumpAt == Long.MIN_VALUE || finalPass || (t - lastDumpAt >= dumpGapMs && readListed() != true)
            if (dumpNow) {
                lastDumpAt = t
                last = onePass(sessions, readPolicy, readFlinger) ?: return ProofResult.Proven
            }
            if (now() + passGapMs >= deadline) return ProofResult.Unproven(last)
            sleep(passGapMs)
        }
    }

    /** One pass: null when proven, else why not. */
    private fun onePass(sessions: Set<Int>, readPolicy: () -> String?, readFlinger: () -> String?): ProofCode? {
        val policyText = readPolicy() ?: return ProofCode.READ_TIMEOUT
        val flingerText = readFlinger() ?: return ProofCode.READ_TIMEOUT
        val policy = parseAudioPolicy(policyText)?.takeIf { it.structureIsPositive } ?: return ProofCode.UNPARSEABLE
        val refs = parseFlingerRefs(flingerText) ?: return ProofCode.UNPARSEABLE
        return if (sessions.any { it in policy.sessions || it in refs }) ProofCode.STILL_LISTED else null
    }

    const val TOTAL_MS = 1_500L
    const val PASS_GAP_MS = 100L

    /** The fewest ms between two dump passes once the binder read is used (the sweep's 300-500 ms). */
    const val DUMP_GAP_MS = 500L
    const val READ_MS = 600L

    /** The bound of the binder read of the recording monitor between dump passes. */
    const val BINDER_READ_MS = 200L
}
