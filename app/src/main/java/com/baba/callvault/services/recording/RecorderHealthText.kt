/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LogTemplate
import com.baba.callvault.utils.safelog.templates.VoipLines as V

/**
 * The recorder's capture-health text, parsed into typed lines (BabApps #484 R2 round 2, review G12B2R2-R1-G-H1). The recorder
 * writes these lines from fixed templates of its own code, so each has an anchored regex here and prints the same bytes through
 * [VoipLines]; a line no regex matches is a skeleton of that ONE line (capped first), counted, and never dropped.
 *
 * Every regex is anchored ([Regex.matchEntire]), the input is capped at [MAX_LINE] before matching, and no regex has a nested
 * quantifier, so recorder input cannot make one run long (RecorderTextReDoSTest feeds each parser 64 KB of garbage).
 */
internal object RecorderHealthText {

    const val MAX_LINE = 1_200
    private const val MAX_LINES = 31

    fun cap(text: String): String = if (text.length <= MAX_LINE) text else text.take(MAX_LINE)
    fun skeleton(text: String): Arg = Arg.skeleton(cap(text))
    fun word(t: LogTemplate): Arg = CallWords.word(t)
    fun line(t: LogTemplate, vararg args: Arg): Arg = Arg.line(SafeLine.of(t, *args))
    fun empty(): Arg = Arg.list(emptyList(), ListSep.SPACE)

    /** What the old code logged when no typed shape matched: a skeleton, so the line is kept and nothing in it is read as typed. */
    fun orSkeleton(text: String, parsed: Arg?): Arg = parsed ?: skeleton(text)

    private fun ms(g: String): Arg = Arg.ms(g.toLong())
    private fun count(g: String): Arg = Arg.count(g.toInt())

    // ---- mic contention (MicYield.evidenceLine) ----

    private val MIC_CONTENTION = Regex(
        """MIC_CONTENTION: (\S{1,200}) \(src=(\w{1,40})\) was silenced after our mic re-take #(\d{1,6}), seen (\d{1,9})ms into the capture, """ +
            """check took (\d{1,9})ms; (its capture was silenced after our own capture start, no other client started the mic between; )?""" +
            """(the same capture was still silenced on a second dump; |a second dump did not confirm it; )?""" +
            """action=(yielded \(our mic released, recording stopped\)|kept re-taking \(yield is off\))""",
    )

    fun micContention(text: String): Arg? {
        val m = MIC_CONTENTION.matchEntire(cap(text)) ?: return null
        val (pack, src, retake, at, check, own, second, action) = m.destructured
        return line(
            V.RT_MC, Arg.pkg(pack), Arg.code(RecorderTextNames.source(src)), Arg.seq(retake.toInt()), ms(at), ms(check),
            if (own.isEmpty()) empty() else word(V.RT_MC_OWN),
            when {
                second.isEmpty() -> empty()
                second.startsWith("the same") -> word(V.RT_MC_SECOND_SAME)
                else -> word(V.RT_MC_SECOND_NOT)
            },
            word(if (action.startsWith("yielded")) V.RT_MC_YIELDED else V.RT_MC_KEPT),
        )
    }

    // ---- mic mute (MicMuteWatch, NearCapture) ----

    private val MUTE_ON = Regex("""VoIP system mic mute turned on at (\d{1,9})ms( \(already on at capture start: suspect, possibly stale\))?""")
    private val MUTE_OFF = Regex("""VoIP mic unmuted at (\d{1,9})ms after (\d{1,9})ms""")
    private val MUTE_SUMMARY = Regex("""VoIP mic mute summary: spells=(\d{1,7}) mutedMs=(\d{1,9}) retakesAvoided=(\d{1,7})""")
    private val MUTE_UNREADABLE = Regex("""VoIP mic mute state unreadable \(([^)]{1,300})\); re-takes behave as without mute detection""")
    private val THREW = Regex("""threw ([A-Za-z_$][\w$]{0,63})(?:: .{0,250})?""")
    private val STALE_MAX = Regex("""VoIP stale mute: (\d{1,3}) re-takes already made and the mic is still zero; no more re-takes under this mute""")

    private val FIXED_MUTE: Map<String, V> = listOf(
        V.RT_MUTE_STALE_LIVE, V.RT_MUTE_STALE_NOT_CAPTURING, V.RT_MUTE_STALE_UNKNOWN, V.RT_MUTE_STALE_UNTOLD, V.RT_MUTE_STALE_NO_RETAKE, V.RT_NEAR_SILENCED_AT_START, V.RT_MUTE_BEGAN_LIVE, V.RT_MUTE_BEGAN_NOT,
    ).associateBy { it.text }

    fun mute(text: String): Arg? {
        val t = cap(text)
        FIXED_MUTE[t]?.let { return word(it) }
        MUTE_ON.matchEntire(t)?.let { return line(V.RT_MUTE_ON, ms(it.groupValues[1]), if (it.groupValues[2].isEmpty()) empty() else word(V.RT_MUTE_ON_SUSPECT)) }
        MUTE_OFF.matchEntire(t)?.let { return line(V.RT_MUTE_OFF, ms(it.groupValues[1]), ms(it.groupValues[2])) }
        MUTE_SUMMARY.matchEntire(t)?.let { return line(V.RT_MUTE_SUMMARY, count(it.groupValues[1]), ms(it.groupValues[2]), count(it.groupValues[3])) }
        STALE_MAX.matchEntire(t)?.let { return line(V.RT_MUTE_STALE_MAX, count(it.groupValues[1])) }
        MUTE_UNREADABLE.matchEntire(t)?.let { return unreadable(it.groupValues[1]) }
        return null
    }

    /** `returned no answer`, or `threw Class: message` whose message is dropped (an exception message is never logged). */
    private fun unreadable(note: String): Arg? {
        if (note == V.RT_MUTE_NO_ANSWER.text) return line(V.RT_MUTE_UNREADABLE, word(V.RT_MUTE_NO_ANSWER))
        val cls = THREW.matchEntire(note)?.groupValues?.get(1) ?: return null
        return line(V.RT_MUTE_UNREADABLE, line(V.RT_MUTE_THREW, ReportedFailureClasses.arg(cls)))
    }

    // ---- mic quiet (QuietMicStreak, NearCapture.endNote) ----

    private val QUIET_RUNS = Regex("""VoIP near quiet runs: (\d{1,7}) quiet runs \((\d{1,7}) checks\), Android says not silenced: no re-take; longest (\d{1,9})ms \((\d{1,7}) checks\)""")
    private val QUIET_LONG = Regex("""VoIP near quiet runs: (\d{1,7}) runs over 10 s with Android saying not silenced and no re-take \(a dead mic would look the same\)""")
    private val RETAKES_SKIPPED = Regex(
        """VoIP near re-takes skipped: (\d{1,7}) quiet runs \((\d{1,7}) while another app captured, (\d{1,7}) while other captures were unreadable\); the call app keeps its mic; last other capture: (uid (\d{1,9}) audio source (\d{1,5})|none read)""",
    )
    private val QUIET_ENDED = Regex("""VoIP near mic quiet after the call audio ended \(mode left call mode at (-?\d{1,9})ms\): no re-take""")

    /** The "last other capture" part of the re-takes-skipped line: a uid and an audio source number, or "none read". */
    private fun lastOther(whole: String, uid: String, source: String): Arg = Arg.line(if (whole == "none read") SafeLine.of(V.RT_RETAKES_LAST_NONE) else SafeLine.of(V.RT_RETAKES_LAST_OTHER, Arg.uid(uid.toInt()), Arg.status(source.toInt())))

    fun quiet(text: String): Arg? {
        val t = cap(text)
        QUIET_RUNS.matchEntire(t)?.let { return line(V.RT_QUIET_RUNS, count(it.groupValues[1]), count(it.groupValues[2]), ms(it.groupValues[3]), count(it.groupValues[4])) }
        QUIET_LONG.matchEntire(t)?.let { return line(V.RT_QUIET_LONG, count(it.groupValues[1])) }
        QUIET_ENDED.matchEntire(t)?.let { return line(V.RT_NEAR_QUIET_ENDED, ms(it.groupValues[1])) }
        RETAKES_SKIPPED.matchEntire(t)?.let {
            val g = it.groupValues
            return Arg.line(SafeLine.of(V.RT_RETAKES_SKIPPED, Arg.count(g[1].toInt()), Arg.count(g[2].toInt()), Arg.count(g[3].toInt()), lastOther(g[4], g[5], g[6])))
        }
        return null
    }

    // ---- the sync summary (VoipSyncLedger.summary) ----

    private const val OFFSET = """(?:[+-]\d{1,9}ms|n/a)"""
    private const val NUM = """\d{1,9}"""
    private val SYNC = Regex(
        """VoIP sync summary file=(\d{1,7}\.\d)s wall=(\d{1,7}\.\d)s offset first=($OFFSET) last=($OFFSET) min=($OFFSET) max=($OFFSET) """ +
            """\(\+ = far party late, - = early\) near\{read=($NUM) sub=($NUM) stall=($NUM) drop=($NUM) disc=($NUM) q=($NUM) zero=($NUM) """ +
            """retake=($NUM)/(-?$NUM)ms\(silenced=($NUM) quiet=($NUM) unknown=($NUM)\) ts=(read-?|hal)\} """ +
            """far\{read=($NUM) sub=($NUM) stall=($NUM) drop=($NUM) disc=($NUM) q=($NUM) ts=(read-?|hal)\} """ +
            """firstSecondPeak near=(-?$NUM) far=(-?$NUM) nearSpeechMs=($NUM)""",
    )

    private fun offset(text: String): Arg = when {
        text == "n/a" -> word(V.RT_OFFSET_NA)
        text.startsWith("+") -> line(V.RT_OFFSET_PLUS, ms(text.removePrefix("+").removeSuffix("ms")))
        else -> line(V.RT_OFFSET_MINUS, ms(text.removeSuffix("ms")))
    }

    private fun timeSource(text: String): Arg = word(when (text) { "hal" -> V.RT_TS_HAL; "read-" -> V.RT_TS_READ_MINUS; else -> V.RT_TS_READ })

    private fun signed(g: String): Arg = Arg.status(g.toInt())

    fun sync(text: String): Arg? {
        val g = SYNC.matchEntire(cap(text))?.groupValues ?: return null
        val near = line(
            V.RT_SIDE_NEAR, count(g[7]), count(g[8]), count(g[9]), count(g[10]), count(g[11]), count(g[12]), count(g[13]), count(g[14]),
            ms(g[15]), count(g[16]), count(g[17]), count(g[18]), timeSource(g[19]),
        )
        val far = line(V.RT_SIDE_FAR, count(g[20]), count(g[21]), count(g[22]), count(g[23]), count(g[24]), count(g[25]), timeSource(g[26]))
        return line(
            V.RT_SYNC, Arg.dec(g[1].toDouble(), 1), Arg.dec(g[2].toDouble(), 1), offset(g[3]), offset(g[4]), offset(g[5]), offset(g[6]),
            near, far, signed(g[27]), signed(g[28]), ms(g[29]),
        )
    }

    // ---- faults (VoipCaptureSession.reportFault, CaptureFaultLines) ----

    private val FINISH = Regex("""VoIP capture finish: eos=(true|false) mux=(ok|threw) wedged=(true|false)""")
    private val WEDGED = Regex("""VoIP encoder wedged: it took no input for (\d{1,9}) ms""")
    private val SIDE_ENDED = Regex("""VoIP (near|far) capture stopped reading \(read=(-?\d{1,6}) ([A-Z_]{1,24}|code -?\d{1,6})\) at (\d{1,9})ms; the rest of the call has no (near|far) audio""")
    private val THREAD = Regex("""(VoIP capture loop) failed and the capture ended there: (.{1,600})""")
    private val FRESH = Regex("""VoIP (resume \(far\)|resume|re-take) opened a mic record while the capture was ending; released it at once \(#(\d{1,6})\)""")
    private val STOP_FEEDERS = Regex("""VoIP stop: (\d{1,6}) feeder thread\(s\) still reading after (\d{1,9})ms; releasing the records anyway""")
    private val STOP_WRITER = Regex("""VoIP stop: the capture thread is still finishing the file after (\d{1,9})ms; it finishes on its own""")

    private fun readName(text: String): Arg? {
        RecorderTextNames.readError(text)?.let { return Arg.code(it) }
        val n = text.removePrefix("code ").takeIf { text.startsWith("code ") }?.toIntOrNull() ?: return null
        return line(V.RT_READ_CODE_OTHER, Arg.status(n))
    }

    fun fault(text: String): Arg? {
        val t = cap(text)
        FINISH.matchEntire(t)?.let { return line(V.RT_FAULT_FINISH, Arg.flag(it.groupValues[1].toBoolean()), word(if (it.groupValues[2] == "ok") V.RT_MUX_OK else V.RT_MUX_THREW), Arg.flag(it.groupValues[3].toBoolean())) }
        WEDGED.matchEntire(t)?.let { return line(V.RT_FAULT_WEDGED, ms(it.groupValues[1])) }
        SIDE_ENDED.matchEntire(t)?.let { m ->
            val side = RecorderTextNames.side(m.groupValues[1]) ?: return null
            val other = RecorderTextNames.side(m.groupValues[5]) ?: return null
            return line(V.RT_FAULT_SIDE_ENDED, Arg.code(side), Arg.status(m.groupValues[2].toInt()), readName(m.groupValues[3]) ?: return null, ms(m.groupValues[4]), Arg.code(other))
        }
        THREAD.matchEntire(t)?.let { m -> return line(V.RT_FAULT_THREAD, word(V.RT_FAULT_THREAD_WHAT_LOOP), RecorderFailureText.parse(m.groupValues[2])) }
        FRESH.matchEntire(t)?.let { m ->
            val what = when (m.groupValues[1]) { "resume (far)" -> V.RT_FRESH_RESUME_FAR; "resume" -> V.RT_FRESH_RESUME; else -> V.RT_FRESH_RETAKE }
            return line(V.RT_FAULT_FRESH, word(what), Arg.seq(m.groupValues[2].toInt()))
        }
        STOP_FEEDERS.matchEntire(t)?.let { return line(V.RT_FAULT_STOP_FEEDERS, count(it.groupValues[1]), ms(it.groupValues[2])) }
        STOP_WRITER.matchEntire(t)?.let { return line(V.RT_FAULT_STOP_WRITER, ms(it.groupValues[1])) }
        return null
    }

    // ---- read faults and the finish line ----

    private val READ_FAULTS = Regex("""readErrors=(\d{1,9})(?: firstCode=(-?\d{1,6})\(([A-Z_]{1,24}|code -?\d{1,6})\))? longestRun=(\d{1,9}) longestRunMs=(\d{1,9})(?: emptyReads=(\d{1,9}))?(?: recoveredMs=(\d{1,9}))?(?: lostMs=(\d{1,9}))?(?: unreturnedMs=\d{1,9})?""")
    private val FINISH_LINE = Regex("""(prev )?finish: id=(\d{1,7}) state=(FINALISED|UNFINALISED|FAILED) mux=(ok|threw|none) eos=(ok|no|none)""")

    fun readFaults(text: String): Arg? {
        val g = READ_FAULTS.matchEntire(cap(text))?.groupValues ?: return null
        val first = if (g[2].isEmpty()) empty() else line(V.RT_READ_FIRST_CODE, Arg.status(g[2].toInt()), readName(g[3]) ?: return null)
        return line(
            V.RT_READ_FAULTS, count(g[1]), first, count(g[4]), ms(g[5]),
            // g[7] and g[8], the time of the runs the capture recovered from and the time it lost, are accepted and not shown here (the verdict reads unreturnedMs): the call's `direct gaps` line carries what was filled.
            if (g[6].isEmpty()) empty() else line(V.RT_READ_EMPTY, count(g[6])),
        )
    }

    /** What the recorder's `direct gaps:` line says (BabApps #569, #571); numbers only, so nothing here is free text. */
    data class DirectGaps(
        val reopens: Int, val probes: Int, val deadMs: Long, val filledMs: Long, val dropFilledMs: Long, val zeroDropped: Long,
        val splicedMs: Long, val unrecoveredMs: Long, val incidentsNotKeyed: Int, val spans: List<com.baba.callvault.data.health.CapturedGap>,
    )

    private val DIRECT_GAPS = Regex(
        """direct gaps: reopens=(\d{1,6}) probes=(\d{1,6}) deadMs=(\d{1,9}) filledMs=(\d{1,9}) dropFilledMs=(\d{1,9}) zeroDropped=(\d{1,9}) """ +
            """splicedMs=(\d{1,9}) unrecoveredMs=(\d{1,9}) incidentsNotKeyed=(\d{1,6}) spans=(-|\d{1,9}\+\d{1,9}(?:,\d{1,9}\+\d{1,9}){0,7})""",
    )

    /** The `direct gaps:` line of the recorder's own capture health (never the process-global recovery summary after it), or null when there is none or it does not match. */
    fun directGaps(diagnostics: String?): DirectGaps? {
        val own = com.baba.callvault.server.CaptureRecoveryLog.split(diagnostics).first ?: return null
        for (raw in own.lineSequence()) {
            val g = DIRECT_GAPS.matchEntire(cap(raw.trim()))?.groupValues ?: continue
            val spans = if (g[10] == "-") emptyList() else g[10].split(',').mapNotNull { s ->
                val (start, len) = s.split('+').takeIf { it.size == 2 } ?: return@mapNotNull null
                com.baba.callvault.data.health.CapturedGap(start.toLong(), len.toLong())
            }
            return DirectGaps(g[1].toInt(), g[2].toInt(), g[3].toLong(), g[4].toLong(), g[5].toLong(), g[6].toLong(), g[7].toLong(), g[8].toLong(), g[9].toInt(), spans)
        }
        return null
    }

    private fun tri(w: String): Arg = word(if (w == "ok") V.RT_MUX_OK else if (w == "none") V.RT_FINISH_ABSENT else V.RT_MUX_THREW)

    fun finish(text: String): Arg? {
        val g = FINISH_LINE.matchEntire(cap(text))?.groupValues ?: return null
        val eos = word(when (g[5]) { "ok" -> V.RT_FINISH_EOS_OK; "none" -> V.RT_FINISH_ABSENT; else -> V.RT_FINISH_EOS_NO })
        val state = Arg.code(FinishStateName.valueOf(g[3]))
        return line(V.RT_FINISH, if (g[1].isEmpty()) empty() else word(V.RT_FINISH_PREV), Arg.seq(g[2].toInt()), state, tri(g[4]), eos)
    }

    // ---- the whole health text ----

    /** One health line typed, or null when no parser knows it. */
    fun healthLine(text: String): Arg? =
        micContention(text) ?: A11yHealthText.parse(text) ?: mute(text) ?: quiet(text) ?: sync(text) ?: fault(text) ?: readFaults(text) ?: finish(text) ?: com.baba.callvault.server.echo.OpeningLine.typed(text)?.let { Arg.line(it) }

    /** The capture-health text as it was written: one typed or skeleton item per line, plus a count only when a line was not known. */
    fun health(text: String): Arg {
        val lines = text.lines().filter { it.isNotBlank() }
        var unknown = 0
        val items = ArrayList<Arg>(lines.size.coerceAtMost(MAX_LINES))
        for (raw in lines.take(MAX_LINES)) {
            val typed = healthLine(raw.trim())
            if (typed == null) unknown++
            items += typed ?: skeleton(raw)
        }
        val extra = lines.size - MAX_LINES
        if (unknown > 0) items += line(V.RT_UNKNOWN_LINES, count((unknown + extra.coerceAtLeast(0)).toString()))
        else if (extra > 0) items += line(V.RT_UNKNOWN_LINES, count(extra.toString()))
        return Arg.list(items, ListSep.NEWLINE)
    }
}
