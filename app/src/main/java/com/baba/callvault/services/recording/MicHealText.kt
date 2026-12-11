/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.server.RecorderBusy
import com.baba.callvault.server.RecordingConfigFact
import com.baba.callvault.server.StrayReleaseReport
import com.baba.callvault.server.SuccessorSpawn
import com.baba.callvault.services.recording.RecorderHealthText.cap
import com.baba.callvault.services.recording.RecorderHealthText.empty
import com.baba.callvault.services.recording.RecorderHealthText.line
import com.baba.callvault.services.recording.RecorderHealthText.skeleton
import com.baba.callvault.services.recording.RecorderHealthText.word
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MicHealLines as M

/**
 * What a stuck-microphone heal checks after, as a closed list (it was a free String). Each value prints as the words it always did.
 */
enum class CheckAfter(internal val words: M) {
    CARRIER_RECORDING(M.CA_CARRIER_RECORDING),
    VOIP_RECORDING(M.CA_VOIP_RECORDING),
    MANUAL(M.CA_MANUAL),
    DEBUG_BROADCAST(M.CA_DEBUG_BROADCAST),
    ;

    internal fun arg(): Arg = word(words)
}

/**
 * The typed pieces of the stuck-microphone heal's lines (BabApps #484 R3B). Every parser is anchored or reads by prefix, caps its input at
 * [RecorderHealthText.MAX_LINE] before any matching, and has no regex bound over 64. Our own recorder's text is read into typed Args from
 * closed tables; text that no table knows is a skeleton of that piece, never dropped. No class is loaded by name ([ReportedFailureClasses]).
 */
internal object MicHealText {

    // ---- the running microphone ops (Android's dumpsys appops text) ----

    /** `+1d2h3m4s5ms`: the form Android's duration printer gives. A token in any other form is a skeleton. */
    private val DURATION = Regex("""\+?(?:(\d{1,4})d)?(?:(\d{1,3})h)?(?:(\d{1,3})m)?(?:(\d{1,3})s)?(?:(\d{1,4})ms)?""")
    private const val MAX_OPS = 6
    private const val DAY_MS = 86_400_000L
    private const val HOUR_MS = 3_600_000L
    private const val MINUTE_MS = 60_000L
    private const val SECOND_MS = 1_000L

    private fun part(g: MatchResult, i: Int, unit: Long): Long = (g.groupValues[i].toLongOrNull() ?: 0L) * unit

    fun since(token: String): Arg {
        val t = cap(token)
        val m = DURATION.matchEntire(t)
        if (m == null || m.groupValues.drop(1).all { it.isEmpty() }) return skeleton(t)
        val ms = part(m, 1, DAY_MS) + part(m, 2, HOUR_MS) + part(m, 3, MINUTE_MS) + part(m, 4, SECOND_MS) + part(m, 5, 1L)
        return line(M.RN_OP_SINCE, Arg.ms(ms))
    }

    fun sinceList(tokens: List<String>): Arg = Arg.list(tokens.take(MAX_OPS).map { since(it) }, ListSep.COMMA)

    // ---- what the recorder answered to a respawn ----

    private val STARTED = Regex("""started from pid=(\d{1,7})""")
    private const val REFUSED = "refused: "
    private const val NOT_STANDALONE = "this recorder is not a standalone daemon"
    private const val BAD_NONCE = "the nonce is not valid"
    private const val NO_APK = "the app did not say which apk it runs"
    private const val HANDOFF_RACE = "a recording is running (a handoff started after the check)"
    private const val STALE = "${SuccessorSpawn.STALE_APK_TEXT}: this recorder runs from "
    private const val STALE_MIDDLE = " but the app is "
    private const val COULD_NOT_START = "could not start the successor: "
    private const val CLASS_SEP = ": "
    private const val MAX_CLASS = 64

    /** The class a `Class: message` text names (a failure class of the recorder, from the closed table); the message is dropped. */
    private fun failureClass(text: String, sep: String): Arg {
        val name = text.substringBefore(sep)
        return ReportedFailureClasses.arg(if (name.length <= MAX_CLASS) name else "")
    }

    /** The recorder's `respawnSuccessor` answer. */
    fun answer(text: String): Arg {
        val t = cap(text)
        STARTED.matchEntire(t)?.let { return line(M.RA_STARTED, Arg.pid(it.groupValues[1].toInt())) }
        if (!t.startsWith(REFUSED)) return skeleton(t)
        return line(M.RA_REFUSED, refusal(t.removePrefix(REFUSED)))
    }

    private fun refusal(body: String): Arg = when {
        body == NOT_STANDALONE -> word(M.RA_NOT_STANDALONE)
        body == RecorderBusy.RECORDING_TEXT -> word(M.RA_RECORDING_RUNNING)
        body == HANDOFF_RACE -> word(M.RA_RECORDING_HANDOFF)
        body == BAD_NONCE -> word(M.RA_BAD_NONCE)
        body == NO_APK -> word(M.RA_NO_APK)
        body.startsWith(STALE) -> stale(body.removePrefix(STALE))
        body.startsWith(COULD_NOT_START) -> line(M.RA_COULD_NOT_START, failureClass(body.removePrefix(COULD_NOT_START), CLASS_SEP))
        else -> skeleton(body)
    }

    private fun stale(paths: String): Arg {
        val at = paths.indexOf(STALE_MIDDLE)
        if (at < 0) return skeleton(paths)
        return line(M.RA_STALE_APK, Arg.apkPath(paths.substring(0, at)), Arg.apkPath(paths.substring(at + STALE_MIDDLE.length)))
    }

    // ---- the app's own respawn reasons ----

    fun noSuccessor(waitedMs: Long, answer: String): Arg = line(M.RW_NO_SUCCESSOR, Arg.ms(waitedMs), answer(answer))

    /** [arrivalWaitMs] is null when the successor armed just after the wait ended (it was taken late, not waited for). */
    fun arrived(afterMs: Long, arrivalWaitMs: Long?, answer: String, oldBinderAlive: Boolean): Arg =
        if (arrivalWaitMs == null) line(M.RW_ARRIVED_LATE, Arg.ms(afterMs), answer(answer), Arg.flag(oldBinderAlive))
        else line(M.RW_ARRIVED, Arg.ms(afterMs), Arg.ms(arrivalWaitMs), answer(answer), Arg.flag(oldBinderAlive))

    // ---- the in-place release report (decoded already: its text had `; , | : =` turned into `_`) ----

    private val HELD_FOR = Regex("""held handoff record \(held for (\d{1,7}) s\)""")
    private const val HELD_UNKNOWN = "held handoff record (held for an unknown time)"
    private const val HANDOFF_FAILED = "handoff release failed_ "
    private const val ERROR_SEP = "_ "
    private val DIRECT = Regex("""direct capture \(source_(\d{1,4})_ ch_(\d{1,2})\)""")
    private val HANDOFF = Regex("""handoff \(source_([A-Za-z0-9-]{1,40})_ ch_(\d{1,2})\)""")
    private const val MAX_CAPTURES = 8
    private const val MAX_CONFIGS = 8

    private fun handoff(text: String): Arg {
        val t = cap(text)
        HELD_FOR.matchEntire(t)?.let { return line(M.HO_HELD, Arg.seconds(it.groupValues[1].toLong())) }
        if (t == HELD_UNKNOWN) return word(M.HO_HELD_LONG)
        if (t.startsWith(HANDOFF_FAILED)) return line(M.HO_FAILED, failureClass(t.removePrefix(HANDOFF_FAILED), ERROR_SEP))
        return skeleton(t)
    }

    private fun captureLabel(label: String): Arg {
        val t = cap(label)
        when (t) {
            "VoIP far-party sink" -> return word(M.SL_VOIP_FAR)
            "VoIP mic" -> return word(M.SL_VOIP_MIC)
            "VoIP mic re-take" -> return word(M.SL_VOIP_MIC_RETAKE)
            "self-test mic" -> return word(M.SL_SELF_TEST)
            "debug leak" -> return word(M.SL_DEBUG_LEAK)
        }
        DIRECT.matchEntire(t)?.let { return line(M.SL_DIRECT, Arg.count(it.groupValues[1].toInt()), Arg.count(it.groupValues[2].toInt())) }
        HANDOFF.matchEntire(t)?.let { m ->
            val source = ScrcpyAudioSource.entries.firstOrNull { it.cliKey == m.groupValues[1] } ?: return skeleton(t)
            return line(M.SL_HANDOFF, Arg.code(source), Arg.count(m.groupValues[2].toInt()))
        }
        return skeleton(t)
    }

    private fun released(r: StrayReleaseReport): Arg =
        if (r.released.isEmpty()) word(M.SR_NOTHING)
        else Arg.list(
            r.released.take(MAX_CAPTURES).map {
                line(
                    M.SR_CAPTURE, captureLabel(it.label), Arg.count(it.sessionId),
                    if (it.wasStarted) word(M.SR_WAS_STARTED) else empty(),
                    it.error?.let { e -> line(M.SR_ERROR, failureClass(e, ERROR_SEP)) } ?: empty(),
                )
            },
            ListSep.COMMA,
        )

    private fun configs(list: List<RecordingConfigFact>?): Arg = when {
        list == null -> word(M.SR_UNREADABLE)
        list.isEmpty() -> word(M.SR_NONE)
        else -> Arg.list(
            list.take(MAX_CONFIGS).map {
                line(M.SR_CONFIG, Arg.uid(it.uid), it.pid?.let { p -> Arg.pid(p) } ?: word(M.SR_NOT_SAID), Arg.count(it.sessionId), it.source?.let { s -> Arg.count(s) } ?: word(M.SR_NOT_SAID))
            },
            ListSep.COMMA,
        )
    }

    /** The recorder's refusal text of a release (the busy reasons it can give). */
    fun refusalOfRelease(text: String): Arg = refusal(cap(text))

    /** What the in-place release report says, in the words `StrayReleaseReport.describe()` always used. */
    fun release(r: StrayReleaseReport): SafeLine = SafeLine.of(
        M.SR_REPORT, Arg.pid(r.hostPid), Arg.uid(r.hostUid),
        r.refusedBecause?.let { line(M.SR_REFUSED, refusalOfRelease(it)) } ?: empty(),
        r.handoffReleased?.let { line(M.SR_HANDOFF, handoff(it)) } ?: empty(),
        released(r), Arg.count(r.scrcpyKilled),
        Arg.list(r.ownSessionIds.map { Arg.count(it) }, ListSep.COMMA),
        configs(r.before), configs(r.after),
    )

    // ---- the heal's own state ----

    fun problemState(state: MicHealProblem.State): Arg =
        state.kind?.let { line(M.CK_PROBLEM_KIND, Arg.code(it), Arg.count(state.streak)) } ?: word(M.CK_PROBLEM_NONE)
}
