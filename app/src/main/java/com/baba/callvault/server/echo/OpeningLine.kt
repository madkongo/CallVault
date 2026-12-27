/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogKeyed
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.EchoStartLines

/**
 * The `opening:` line of an app call's capture diagnostics (BabApps #698, design §2 and D14): what the recorder can offer to
 * correct the start of that recording. The recorder writes it, the app reads it, both here. An older recorder never sends it.
 * A line that is not exactly one of these forms is [Read.Unusable], and the recording stays as it is.
 */
internal object OpeningLine {

    /** How far the corrected start reaches: [A] up to just after the delay went live, [B] the whole file. */
    enum class Rule { A, B }

    /** Why there is no copy of the opening. */
    enum class Off(override val logKey: String) : LogKeyed {
        MEMORY("memory"), COPY("copy"), CHUNK("chunk-not-taken"), LOOP("capture-loop"), END("end"), LINE_UP("line-up-failed"),
    }

    /** [swapFrames] counts encoded frames. For rule [Rule.B] it is the recorder's own count; the file's count decides. */
    data class Ready(
        val id: Long, val rule: Rule, val delayMs: Long, val swapFrames: Int,
        val codec: ScrcpyAudioCodec, val bitRate: Int, val channels: Int,
    )

    sealed interface Read {
        /** No line, or one that says there is nothing to correct. */
        object Nothing : Read
        object Unusable : Read
        data class Offer(val ready: Ready) : Read
    }

    val NONE: String = SafeLine.of(EchoStartLines.OPENING_NONE).render()
    val DROPPED: String = SafeLine.of(EchoStartLines.OPENING_DROPPED).render()

    fun off(reason: Off): String = offLine(reason).render()
    fun late(id: Long, delayMs: Long, atMs: Long): String = lateLine(id, delayMs, atMs).render()
    fun ready(ready: Ready): String = readyLine(ready).render()

    private fun offLine(reason: Off) = SafeLine.of(EchoStartLines.OPENING_OFF, Arg.code(reason))
    private fun lateLine(id: Long, delayMs: Long, atMs: Long) = SafeLine.of(EchoStartLines.OPENING_LATE, Arg.seq(id), Arg.ms(delayMs), Arg.ms(atMs))
    private fun readyLine(r: Ready) = SafeLine.of(
        EchoStartLines.OPENING_READY, Arg.seq(r.id), Arg.code(r.rule), Arg.ms(r.delayMs), Arg.count(r.swapFrames),
        Arg.code(r.codec), Arg.count(r.bitRate), Arg.count(r.channels),
    )

    private const val PREFIX = "opening: "
    private val OFF = Regex("""opening: off reason=([a-z-]{1,20})""")
    private val LATE = Regex("""opening: late id=(\d{1,7}) delayMs=(\d{1,3}) atMs=(\d{1,9})""")
    private val READY = Regex("""opening: ready id=(\d{1,7}) rule=(A|B) delayMs=(\d{1,3}) swapFrames=(\d{1,7}) codec=(opus|aac) bitRate=(\d{1,7}) channels=(1|2)""")

    /** The `opening:` lines in [diagnostics], trimmed. */
    fun linesIn(diagnostics: String?): List<String> =
        diagnostics?.lineSequence()?.map { it.trim() }?.filter { it.startsWith(PREFIX) }?.toList().orEmpty()

    /** [line] as a typed line for the always-on log, or null when it is not one of ours. */
    fun typed(line: String): SafeLine? {
        if (line == NONE) return SafeLine.of(EchoStartLines.OPENING_NONE)
        if (line == DROPPED) return SafeLine.of(EchoStartLines.OPENING_DROPPED)
        OFF.matchEntire(line)?.let { m -> return Off.entries.firstOrNull { it.logKey == m.groupValues[1] }?.let(::offLine) }
        LATE.matchEntire(line)?.destructured?.let { (id, delay, at) -> return lateLine(id.toLong(), delay.toLong(), at.toLong()) }
        return parseReady(line)?.let(::readyLine)
    }

    private fun parseReady(line: String): Ready? {
        val (id, rule, delay, swap, codec, rate, channels) = READY.matchEntire(line)?.destructured ?: return null
        return Ready(id.toLong(), Rule.valueOf(rule), delay.toLong(), swap.toInt(), ScrcpyAudioCodec.fromKey(codec), rate.toInt(), channels.toInt())
    }

    /** What the recorder offers for capture [id]: its own `ready` line, else a doubt when any line cannot be read or is another capture's. */
    fun read(diagnostics: String?, id: Long?): Read {
        val lines = linesIn(diagnostics)
        val offers = lines.mapNotNull(::parseReady)
        offers.firstOrNull { it.id == id }?.let { return Read.Offer(it) }
        return if (offers.isNotEmpty() || lines.any { typed(it) == null }) Read.Unusable else Read.Nothing
    }
}
