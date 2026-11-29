/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.RecorderHealthText.cap
import com.baba.callvault.services.recording.RecorderHealthText.empty
import com.baba.callvault.services.recording.RecorderHealthText.line
import com.baba.callvault.services.recording.RecorderHealthText.skeleton
import com.baba.callvault.services.recording.RecorderHealthText.word
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.FailureText
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.templates.VoipLines as V

/**
 * A failure the recorder wrote as text, typed (BabApps #484 R2 round 2). Two shapes, both from the recorder's own code:
 * `FailureText.render` (`Class`, `Class (errno 13 EACCES)`, `Class (at Frame:line)`) and `CaptureRecoveryLog.reason`
 * (`Class: detail, detail`). The class is read from the closed table [ReportedFailureClasses] (an unknown one prints
 * `unrecognised` and a count), the errno from FailureText's table, a frame's class from [RecorderTextNames.frameClass] and its
 * line as a number; the frame's METHOD is not kept (class and line name the place). A piece no rule knows is a skeleton of that
 * piece. No class is loaded by name.
 */
internal object RecorderFailureText {

    private val RENDERED = Regex("""([A-Za-z_$][\w$]{0,63})(?: \((.{1,300})\))?""")
    private val REASON = Regex("""([A-Za-z_$][\w$]{0,63}): (.{1,300})""")
    private val ERRNO = Regex("""errno (\d{1,3}) ([A-Z0-9]{1,16})""")
    private val FRAME = Regex("""at ([A-Za-z_$][\w$]{0,63})\.([\w$<>]{1,64}):(\d{1,6})""")
    private const val MAX_PIECES = 8
    private const val MISSING = "missing: "

    fun parse(text: String): Arg {
        val t = cap(text).trim()
        RENDERED.matchEntire(t)?.let { m ->
            val cls = ReportedFailureClasses.arg(m.groupValues[1])
            return if (m.groupValues[2].isEmpty()) cls else line(V.RT_FAILURE_PAREN, cls, pieces(m.groupValues[2]))
        }
        REASON.matchEntire(t)?.let { m -> return line(V.RT_REASON, ReportedFailureClasses.arg(m.groupValues[1]), pieces(m.groupValues[2])) }
        return skeleton(t)
    }

    private fun pieces(detail: String): Arg {
        val parts = detail.split(", ").take(MAX_PIECES)
        return Arg.list(parts.mapIndexed { i, p -> piece(p, i) }, ListSep.COMMA)
    }

    private fun piece(p: String, index: Int): Arg {
        ERRNO.matchEntire(p)?.let { m ->
            val n = m.groupValues[1].toInt()
            if (FailureText.ERRNO[m.groupValues[2]] == n) return Arg.errno(n)
        }
        FRAME.matchEntire(p)?.let { m ->
            val cls = RecorderTextNames.frameClass(m.groupValues[1])?.let { Arg.cls(it) } ?: ReportedFailureClasses.arg(m.groupValues[1])
            return line(V.RT_REASON_FRAME, cls, Arg.seq(m.groupValues[3].toInt()))
        }
        val bare = p.removePrefix(MISSING)
        RecorderTextNames.channelField(bare)?.let { f -> return if (p.startsWith(MISSING)) line(V.RT_REASON_MISSING, Arg.code(f)) else Arg.code(f) }
        return skeleton(p)
    }
}

/** The recorder's capture-recovery summary (CaptureRecoveryLog.drain), typed event by event. */
internal object RecorderRecoveryText {

    private const val EVENT_SEP = "; "
    private const val STEP_SEP = " > "
    private const val MAX_STEPS = 8
    private const val MAX_EVENTS = 12

    private val EVENT_HEAD = Regex("""(sink|mic)( \(resume\)| re-take)?( start)?=|capture fault=""")
    private val EVENT = Regex("""(sink|mic)( \(resume\)| re-take)?( start)?=(.{0,700})|capture fault=(.{0,700})""")
    private val MORE = Regex("""\(\+(\d{1,6}) more\)""")
    private val SHELLAPP = Regex("""shellApp=(.{1,40})""")
    private val STEP_REASON = Regex("""(ctor failed|ctor crashed|rebuild failed|retry failed|start failed again|crashed)\((.{0,400})\)""")
    private val STEP_REBUILT = Regex("""rebuilt\((A17 layout|old layout|layout unknown)\)""")
    private val STEP_REFUSED = Regex("""shellApp refused\((.{0,400})\)""")
    private val RUNTIME_CLASS = Regex("""\(([A-Za-z_$][\w$]{0,63})""")

    private val PLAIN: Map<String, V> = mapOf(
        "normal" to V.RT_RECOVERY_NORMAL, "shellApp install failed" to V.RT_STEP_INSTALL_FAILED, "shellApp installed" to V.RT_STEP_INSTALLED,
        "retry ok" to V.RT_STEP_RETRY_OK, "started" to V.RT_STEP_STARTED,
    )
    private val REASON_STEP: Map<String, V> = mapOf(
        "ctor failed" to V.RT_STEP_CTOR_FAILED, "ctor crashed" to V.RT_STEP_CTOR_CRASHED, "rebuild failed" to V.RT_STEP_REBUILD_FAILED,
        "retry failed" to V.RT_STEP_RETRY_FAILED, "start failed again" to V.RT_STEP_START_FAILED_AGAIN, "crashed" to V.RT_STEP_CRASHED,
    )
    private val SHELLAPP_STATES: Map<String, V> = mapOf(
        "no" to V.RT_SHELLAPP_NO, "installed(process uid)" to V.RT_SHELLAPP_PROCESS, "installed(shell uid)" to V.RT_SHELLAPP_SHELL, "?" to V.RT_SHELLAPP_UNKNOWN,
    )

    /** One step of an event's chain, or null when no rule knows it. */
    fun step(text: String): Arg? {
        PLAIN[text]?.let { return word(it) }
        STEP_REASON.matchEntire(text)?.let { m -> return line(REASON_STEP.getValue(m.groupValues[1]), RecorderFailureText.parse(m.groupValues[2])) }
        STEP_REBUILT.matchEntire(text)?.let { m ->
            val layout = when (m.groupValues[1]) { "A17 layout" -> V.RT_LAYOUT_A17; "old layout" -> V.RT_LAYOUT_OLD; else -> V.RT_LAYOUT_UNKNOWN }
            return line(V.RT_STEP_REBUILT, word(layout))
        }
        STEP_REFUSED.matchEntire(text)?.let { m -> return line(V.RT_STEP_REFUSED, refusal(m.groupValues[1])) }
        return null
    }

    /** ShellApplicationRepairGate.refusal's two texts: the words stay, the exception message after them is dropped. */
    private fun refusal(why: String): Arg = when {
        why.startsWith(V.RT_REFUSED_NOT_CONTEXT.text) -> word(V.RT_REFUSED_NOT_CONTEXT)
        why.startsWith(V.RT_REFUSED_RUNTIME.text.substringBefore(" ({})")) -> {
            val cls = RUNTIME_CLASS.find(why.removePrefix(V.RT_REFUSED_RUNTIME.text.substringBefore(" ({})")).take(80))?.groupValues?.get(1)
            line(V.RT_REFUSED_RUNTIME, if (cls != null) ReportedFailureClasses.arg(cls) else skeleton(why))
        }
        else -> skeleton(why)
    }

    private fun outcome(text: String): Arg {
        val steps = text.split(STEP_SEP).take(MAX_STEPS)
        return steps.map { step(it) ?: skeleton(it) }.reduce { acc, next -> line(V.RT_STEP_JOIN_PAIR, acc, next) }
    }

    private fun event(text: String): Arg {
        val m = EVENT.matchEntire(text) ?: return skeleton(text)
        if (m.groupValues[1].isEmpty()) return line(V.RT_RECOVERY_EVENT, word(V.RT_LABEL_FAULT), empty(), RecorderHealthText.fault(m.groupValues[5]) ?: skeleton(m.groupValues[5]))
        val base = m.groupValues[1] + m.groupValues[2]
        val label = when (base) {
            "sink" -> V.RT_LABEL_SINK; "mic" -> V.RT_LABEL_MIC; "sink (resume)" -> V.RT_LABEL_SINK_RESUME
            "mic (resume)" -> V.RT_LABEL_MIC_RESUME; "mic re-take" -> V.RT_LABEL_MIC_RETAKE; else -> return skeleton(text)
        }
        return line(V.RT_RECOVERY_EVENT, word(label), if (m.groupValues[3].isEmpty()) empty() else word(V.RT_LABEL_START_SUFFIX), outcome(m.groupValues[4]))
    }

    /** Events start at a known label (a fault line holds `; `), so the summary is split there, not on every `; `. */
    private fun events(text: String): List<String> {
        val out = ArrayList<String>()
        for (token in text.split(EVENT_SEP)) {
            if (out.isEmpty() || EVENT_HEAD.find(token)?.range?.first == 0 || MORE.matches(token) || SHELLAPP.matches(token)) out += token
            else out[out.size - 1] = out.last() + EVENT_SEP + token
        }
        return out
    }

    fun summary(text: String): Arg {
        val items = events(cap(text)).take(MAX_EVENTS).map { e ->
            MORE.matchEntire(e)?.let { line(V.RT_RECOVERY_MORE, Arg.count(it.groupValues[1].toInt())) }
                ?: SHELLAPP.matchEntire(e)?.let { m -> SHELLAPP_STATES[m.groupValues[1]]?.let { line(V.RT_RECOVERY_SHELLAPP, word(it)) } }
                ?: event(e)
        }
        return Arg.list(items, ListSep.SEMICOLON)
    }
}

/** The recorder start's own words (RecorderStart.voip's log callback): two fixed texts of our own code. */
internal object RecorderStartText {
    private val LEVEL = Regex("""journal: the recorder's level could not be read \(([A-Za-z_$][\w$]{0,63})\); this start uses the old method, the next one asks again""")

    fun startWords(text: String): Arg {
        val t = cap(text)
        if (t == V.RT_JOURNAL_OFF_OLD_RECORDER.text) return word(V.RT_JOURNAL_OFF_OLD_RECORDER)
        LEVEL.matchEntire(t)?.let { return line(V.RT_JOURNAL_LEVEL_UNREADABLE, ReportedFailureClasses.arg(it.groupValues[1])) }
        return skeleton(t)
    }
}
