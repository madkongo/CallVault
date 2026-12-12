/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.ReportedFailureClasses
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.WireBudget
import com.baba.callvault.utils.safelog.WireClasses
import com.baba.callvault.utils.safelog.templates.SetupLines
import java.io.ByteArrayOutputStream

/**
 * What the launching shell prints, read line by line (BabApps #484 SJ2 round 3, review R2-1). The launched process is OUR OWN recorder,
 * so its text is parsed, never skeletoned (FIXER-RULES, lesson 2026-11-29):
 * - `RecorderServer starting pid=N uid=N args=a,b` (RecorderServer.main's println): pid and uid typed; the recorder prints only the NUMBER of its
 *   arguments (an older one printed an APK path, an authority and a nonce, whose commas are counted);
 * - a stack trace: the exception line is its class from [ReportedFailureClasses] (the message is dropped), an `at` frame inside our package
 *   is our class and line, a frame outside it is counted, `... N more` is dropped;
 * - any other line is a skeleton of that ONE line, capped, numbered and counted.
 *
 * Parsers are anchored, capped at [MAX_LINE] and have no nested quantifier: the stream is read for at most the drain window, but its text
 * is not ours to trust. A line longer than [MAX_LINE] is cut; a flood of lines is bounded by [MAX_LINES].
 */
internal class LaunchOutputReader {

    private val pending = ByteArrayOutputStream()
    private var overflow = false
    private var lines = 0
    private var other = 0
    private var outsideFrames = 0

    /** The lines [n] bytes of [chunk] complete (a partial line waits for the next chunk). */
    fun feed(chunk: ByteArray, n: Int): List<SafeLine> {
        val out = ArrayList<SafeLine>()
        for (i in 0 until n) {
            val b = chunk[i]
            if (b == NL) {
                handle(takeLine(), out)
            } else if (pending.size() < MAX_LINE) {
                pending.write(b.toInt())
            } else {
                overflow = true
            }
        }
        return out
    }

    /** What is left when the stream ends: the unfinished line and the count of outside frames. */
    fun finish(): List<SafeLine> {
        val out = ArrayList<SafeLine>()
        if (pending.size() > 0 || overflow) handle(takeLine(), out)
        flushOutside(out)
        return out
    }

    private fun takeLine(): String {
        val text = pending.toString(Charsets.UTF_8.name()).trimEnd('\r')
        pending.reset()
        overflow = false
        return text
    }

    private fun handle(line: String, out: MutableList<SafeLine>) {
        if (line.isEmpty()) return
        if (++lines > MAX_LINES) return
        val frame = frameOf(line)
        if (frame != null) {
            if (frame is OurFrame) {
                flushOutside(out)
                out += SafeLine.of(SetupLines.LA_OUT_FRAME, Arg.cls(frame.cls.kotlin), Arg.seq(frame.line))
            } else if (frame is OutsideFrame) {
                outsideFrames++
            }
            return
        }
        flushOutside(out)
        out += parse(line) ?: SafeLine.of(SetupLines.LA_LAUNCH_OUTPUT, Arg.seq(++other), Arg.skeleton(line.take(MAX_SKELETON)))
    }

    private fun flushOutside(out: MutableList<SafeLine>) {
        if (outsideFrames == 0) return
        out += SafeLine.of(SetupLines.LA_OUT_FRAMES_OUTSIDE, Arg.count(outsideFrames))
        outsideFrames = 0
    }

    private fun parse(line: String): SafeLine? = starting(line) ?: exception(line)

    private fun starting(line: String): SafeLine? {
        if (!line.startsWith(STARTING_PID)) return null
        val uidAt = line.indexOf(STARTING_UID, STARTING_PID.length)
        val argsAt = line.indexOf(STARTING_ARGS, maxOf(uidAt, 0))
        if (uidAt < 0 || argsAt < 0) return null
        val pid = number(line.substring(STARTING_PID.length, uidAt)) ?: return null
        val uid = number(line.substring(uidAt + STARTING_UID.length, argsAt)) ?: return null
        val rest = line.substring(argsAt + STARTING_ARGS.length)
        // Since F-end the recorder prints the NUMBER of its arguments (`args=3`); an older recorder still prints them joined by commas.
        val args = rest.takeIf { it.length in 1..MAX_ARG_COUNT_DIGITS }?.toIntOrNull() ?: if (rest.isEmpty()) 0 else rest.count { it == ',' } + 1
        return SafeLine.of(SetupLines.LA_OUT_STARTING, Arg.pid(pid), Arg.uid(uid), Arg.count(args))
    }

    /** `[Exception in thread "x" | Caused by: ]pkg.Class[: message]` where the class is in the closed table (or reads as a failure class). */
    private fun exception(line: String): SafeLine? {
        var rest = line
        var cause = false
        var marked = false
        if (rest.startsWith(CAUSED_BY)) {
            rest = rest.substring(CAUSED_BY.length); cause = true; marked = true
        } else if (rest.startsWith(IN_THREAD)) {
            val close = rest.indexOf('"', IN_THREAD.length)
            if (close < 0 || close > IN_THREAD.length + MAX_THREAD || rest.getOrNull(close + 1) != ' ') return null
            rest = rest.substring(close + 2); marked = true
        }
        val end = rest.indexOf(':').let { if (it < 0) rest.length else it }
        val token = rest.substring(0, end)
        if (!isFqcn(token)) return null
        val simple = token.substringAfterLast('.')
        val known = ReportedFailureClasses.resolve(simple)?.java?.name == token
        if (!known && !marked && !simple.endsWith("Exception") && !simple.endsWith("Error")) return null
        val arg = if (known) ReportedFailureClasses.arg(simple) else ReportedFailureClasses.arg(NOT_LISTED)
        return SafeLine.of(if (cause) SetupLines.LA_OUT_CAUSE else SetupLines.LA_OUT_EXCEPTION, arg)
    }

    private sealed interface Frame
    private class OurFrame(val cls: Class<*>, val line: Int) : Frame
    private object OutsideFrame : Frame
    private object Dropped : Frame

    /** `at pkg.Class.method(File.kt:12)` and `... N more`; null when [line] is neither. */
    private fun frameOf(line: String): Frame? {
        val t = line.trimStart(' ', '\t')
        if (MORE.matchEntire(t) != null) return Dropped
        if (!t.startsWith(AT)) return null
        val open = t.indexOf('(')
        if (open < 0 || !t.endsWith(")")) return OutsideFrame
        val qualified = t.substring(AT.length, open)
        val cls = qualified.substringBeforeLast('.', "")
        if (!cls.startsWith(OUR_PACKAGE) || !isFqcn(cls)) return OutsideFrame
        val colon = t.lastIndexOf(':')
        if (colon < open) return OutsideFrame
        val lineNo = t.substring(colon + 1, t.length - 1).takeIf { it.length in 1..6 && it.all { c -> c in '0'..'9' } }?.toInt() ?: return OutsideFrame
        val resolved = WireClasses.resolve(cls, WireBudget()) ?: return OutsideFrame
        return OurFrame(resolved, lineNo)
    }

    /** One to nine digits, else null. */
    private fun number(s: String): Int? = if (s.length in 1..9 && s.all { it in '0'..'9' }) s.toInt() else null

    private fun isFqcn(s: String): Boolean {
        if (s.isEmpty() || s.length > MAX_FQCN) return false
        var partStart = true
        for (c in s) {
            when {
                c == '.' -> { if (partStart) return false; partStart = true }
                c in 'a'..'z' || c in 'A'..'Z' || c == '_' || c == '$' -> partStart = false
                c in '0'..'9' -> { if (partStart) return false }
                else -> return false
            }
        }
        return !partStart
    }

    private companion object {
        const val NL = '\n'.code.toByte()
        const val MAX_LINE = 1_200
        const val MAX_LINES = 200
        /** An unmatched line is cut to this before its skeleton, which can grow it to about four times. */
        const val MAX_SKELETON = 300
        const val MAX_FQCN = 200
        const val MAX_THREAD = 64
        const val CAUSED_BY = "Caused by: "
        const val IN_THREAD = "Exception in thread \""
        const val AT = "at "
        const val OUR_PACKAGE = "com.baba.callvault."
        /** A name no table holds, so an exception class outside the table reads `unrecognised` and is counted. */
        const val NOT_LISTED = "-"

        const val STARTING_PID = "RecorderServer starting pid="
        const val STARTING_UID = " uid="
        const val STARTING_ARGS = " args="
        private const val MAX_ARG_COUNT_DIGITS = 2
        val MORE = Regex("""\.\.\. \d{1,6} (?:more|common frames omitted)""")
    }
}
