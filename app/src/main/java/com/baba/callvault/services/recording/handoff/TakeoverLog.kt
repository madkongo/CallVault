/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.ProofCode
import com.baba.callvault.server.TakeoverCode
import com.baba.callvault.server.TakeoverCtl
import com.baba.callvault.server.TakeoverTrace
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines as L

/** Every code the recorder's trace can carry, as ONE closed list, so the app parses our own recorder's text into typed arguments (never a skeleton). */
enum class TraceCode {
    NONE, NOT_A_TAKEOVER_WORD,
    TAKEN, REFUSED_NO_TOKEN, REFUSED_NOT_OPEN, REFUSED_ALREADY, REFUSED_OTHER_CAPTURE, REFUSED_BUSY, REFUSED_STOPPED, REFUSED_LATE_OPEN,
    REFUSED_NO_CALL, REFUSED_MODE_UNKNOWN, REFUSED_BAD_ARGS, RELEASE_UNPROVEN, OPEN_FAILED, START_FAILED, ERROR,
    STILL_LISTED, UNPARSEABLE, READ_TIMEOUT, OVERRUN, DROP, STOP, READ_ERROR, APP_GONE,
    OPEN_TIMEOUT, REFUSED_STALE_CALL;

    companion object { fun of(word: String): TraceCode = entries.firstOrNull { it.name == word } ?: NOT_A_TAKEOVER_WORD }
}

/**
 * The always-on lines of a takeover (G02-D2, design §3.9): typed, closed codes, small numbers, never a name or a path. The recorder's own
 * trace (`v1;EVENT;CODE;a;b`) is parsed here into the same kind of line.
 */
object TakeoverLog {
    private fun none(): Arg = Arg.line(SafeLine.of(L.CONT_NO_REASON))

    /** A duration or a count as a small number (under 8 digits), never a long one: a position that can hold a long number is a redaction hazard. */
    internal fun n(v: Long): Arg = Arg.count(v.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())

    fun result(r: TakeoverResult?): SafeLine = when (r) {
        null -> SafeLine.of(L.CONT_FAILED)
        is TakeoverResult.Skipped -> SafeLine.of(L.CONT_SKIPPED, Arg.code(r.code))
        is TakeoverResult.Refused -> {
            val code = r.reply?.code ?: com.baba.callvault.server.TakeoverCode.ERROR
            val why = r.reply?.why
            if (why == null) SafeLine.of(L.CONT_REFUSED, Arg.code(code), Arg.code(r.step)) else SafeLine.of(L.CONT_REFUSED_WHY, Arg.code(code), Arg.code(r.step), Arg.code(why))
        }
        is TakeoverResult.Unknown -> SafeLine.of(L.CONT_UNKNOWN, Arg.code(r.step))
        is TakeoverResult.FirstMissing -> SafeLine.of(L.CONT_FIRST_MISSING, Arg.flag(r.late))
        is TakeoverResult.GateFailed -> SafeLine.of(L.CONT_GATE_FAILED, Arg.code(r.fail), n(r.channel.toLong()), n(r.gapMs))
        is TakeoverResult.Ended -> SafeLine.of(L.CONT_ENDED, Arg.code(r.end), Arg.flag(r.resumed), n(r.streamedMs))
        is TakeoverResult.Stopped -> SafeLine.of(L.CONT_STOPPED, Arg.flag(r.resumed), n(r.streamedMs), Arg.flag(r.tailBounded))
    }

    /** What the both-sides gate said: PASS, PASS with the shape never proven, or FAIL (the code is a separate argument). */
    enum class GateWord { PASS, PASS_SHAPE_UNPROVEN, FAIL }

    /** Why the gate failed, or NONE for a pass: [GateFail] plus the word for "no failure", so the line's position is always a code. */
    enum class GateWhy {
        NONE, SIDES_ZERO, SHAPE_CHANGED_TO_MIXED, SHAPE_CHANGED_TO_MONO, SIDES_TIMEOUT_ZERO;

        companion object {
            fun of(verdict: GateVerdict): GateWhy = (verdict as? GateVerdict.Fail)?.let { entries.firstOrNull { w -> w.name == it.code.name } } ?: NONE
        }
    }

    fun gate(verdict: GateVerdict, measured: CaptureShape, identicalPercent: Int, countedMs: Long): SafeLine {
        val word = when (verdict) {
            is GateVerdict.Pass -> if (verdict.shapeProven) GateWord.PASS else GateWord.PASS_SHAPE_UNPROVEN
            else -> GateWord.FAIL
        }
        val fail = (verdict as? GateVerdict.Fail)
        return SafeLine.of(
            L.CONT_GATE, Arg.code(word), Arg.code(GateWhy.of(verdict)), n((fail?.channel ?: 0).toLong()), Arg.code(measured), n(identicalPercent.toLong()), n(countedMs),
        )
    }

    fun firstFrame(gap: FirstGap.Result): SafeLine = SafeLine.of(L.CONT_FIRST, n(gap.ms), Arg.code(gap.clock))
    fun streamGap(kind: TakeoverCtl.GapKind, ms: Long): SafeLine = SafeLine.of(L.CONT_STREAM_GAP, Arg.code(kind), n(ms))
    fun streamRestored(): SafeLine = SafeLine.of(L.CONT_STREAM_RESTORED)
    fun streamZero(channel: Int, ms: Long): SafeLine = SafeLine.of(L.CONT_STREAM_ZERO, n(channel.toLong()), n(ms))
    fun muteUnreadable(): SafeLine = SafeLine.of(L.CONT_MUTE_UNREADABLE)
    fun tail(ms: Long): SafeLine = SafeLine.of(L.CONT_TAIL, n(ms))

    fun shapeReference(ref: ShapeReference): SafeLine = SafeLine.of(L.CONT_SHAPE_REF, Arg.code(ref.shape), Arg.code(ref.source))

    /** The recorder's trace, one typed line per record; a line that does not parse is dropped, never logged as text. */
    fun recorderLines(trace: String?): List<SafeLine> = takeoverLines(trace) + com.baba.callvault.services.recording.callswitch.CompositeTraceLines.parse(trace)

    private fun takeoverLines(trace: String?): List<SafeLine> = trace.orEmpty().lineSequence().mapNotNull { line ->
        val p = line.split(';')
        if (p.size != 5 || p[0] != TakeoverTrace.VERSION) return@mapNotNull null
        val event = TakeoverTrace.Event.entries.firstOrNull { it.name == p[1] } ?: return@mapNotNull null
        val a = p[3].toLongOrNull() ?: return@mapNotNull null
        val b = p[4].toLongOrNull() ?: return@mapNotNull null
        SafeLine.of(L.TKO_TRACE, Arg.code(event), Arg.code(TraceCode.of(p[2])), n(a), n(b))
    }.toList()
}
