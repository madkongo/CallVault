/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.RecorderServiceImpl
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import kotlinx.coroutines.delay

/**
 * One app call's "Start when they answer" poll loop; the rules per poll are [VoipAnswerHold.decide].
 *
 * Review N17. A poll is a blocking binder call, and cancelling the loop's job does not interrupt it. When the call
 * ended during a poll, the poll came back afterwards ("no notification": WhatsApp removes it at hang-up), the old loop
 * read the call's reset hold flag as "not held yet" and wrote "held until the call is answered" 15 ms after the
 * call's outcome. So every poll is followed by [Host.isLive], and holding, releasing and announcing all go through
 * the host, which refuses once this loop's call is over. "Recording started" is said only when the recording
 * actually captures the call: at the release, or at once when the call is never held.
 */
class VoipAnswerHoldLoop(
    private val host: Host,
    private val normalMode: Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** What the loop reads and does; the coordinator in the app, a fake in tests. */
    interface Host {
        /** This loop's call is still the one being recorded. */
        fun isLive(): Boolean
        /** The host's answer for the call's app ([RecorderServiceImpl.VOIP_ANSWERED] and the rest); null = none. */
        fun poll(): Int?
        /** The ring listener saw this call's ringing picked up. */
        fun ringAnswered(): Boolean
        /** Holds or releases the encode. False when this loop's call is over: nothing was changed. */
        fun setHeld(hold: Boolean): Boolean
        /** The recording captures the call from now: "Recording started". False when the call is over: nothing shown. */
        fun recordingFromNow(): Boolean
        /** The always-on log. */
        fun record(line: SafeLine)
        /** The debug log. */
        fun debug(line: String)
        /** The learning poll proved this app's answer signal (RINGING, then ANSWERED, unheld): remember it. Nothing else changes. */
        fun learnedAnswerSignal(): Unit = Unit
    }

    /**
     * With [learnOnly] (an unheld normal-mode call whose app has no proven answer signal, G03-C design §4.4) the loop asks the host
     * as the hold does but never holds, releases or announces: it stops at the first proof (RINGING read earlier, now ANSWERED), at
     * the end of the call, or after [VoipAnswerHold.MAX_HOLD_MS]. A notice that never shows a ring costs one poll per
     * [VoipAnswerHold.POLL_MS] for that long, once per call, and only until the package is proven.
     */
    suspend fun run(learnOnly: Boolean = false) {
        val startedAt = now()
        var polls = 0
        var seenRinging = false
        var held = false
        while (host.isLive()) {
            val answered = host.poll()
            polls++
            if (!host.isLive()) {
                host.debug("app call answer hold: the call ended during poll $polls; nothing more to hold or release")
                return
            }
            val elapsed = now() - startedAt
            if (learnOnly) {
                if (VoipAnswerHold.provesAnswerSignal(answered, seenRinging)) {
                    host.learnedAnswerSignal()
                    return
                }
                if (answered == RecorderServiceImpl.VOIP_RINGING) seenRinging = true
                if (elapsed >= VoipAnswerHold.MAX_HOLD_MS) return
                delay(VoipAnswerHold.POLL_MS)
                continue
            }
            if (answered == RecorderServiceImpl.VOIP_RINGING) seenRinging = true
            val ringAnswered = host.ringAnswered()
            if (VoipAnswerHold.decide(answered, elapsed, seenRinging, ringAnswered) == VoipAnswerHold.Decision.RELEASE) {
                release(held, polls, elapsed, why(answered, ringAnswered, elapsed))
                return
            }
            if (!held) {
                if (!host.setHeld(true)) {
                    host.debug("app call answer hold: the call ended before the hold could be armed (poll $polls)")
                    return
                }
                held = true
                host.record(SafeLine.of(VoipLines.HOLD_HELD, Arg.line(answerName(answered)), Arg.flag(normalMode)))
            }
            delay(VoipAnswerHold.POLL_MS)
        }
    }

    /**
     * The learning poll of an unheld normal-mode call (G03-C, design §4.4): [run] with `learnOnly`. See [run].
     */
    suspend fun learn() = run(learnOnly = true)

    private fun release(held: Boolean, polls: Int, elapsed: Long, why: SafeLine) {
        if (held && !host.setHeld(false)) {
            host.debug("app call answer hold: the call ended before the release (${why.render()})")
            return
        }
        if (!host.recordingFromNow()) {
            host.debug("app call answer hold: the call ended before the recording could be announced (${why.render()})")
            return
        }
        // Always on (C31): the first LINE calls with the hold are read from these lines.
        host.record(
            if (held) SafeLine.of(VoipLines.HOLD_RELEASED, Arg.count(polls), Arg.line(why), Arg.ms(elapsed), Arg.flag(normalMode))
            else SafeLine.of(VoipLines.HOLD_NOT_HELD, Arg.line(why), Arg.flag(normalMode))
        )
    }

    private fun why(answered: Int?, ringAnswered: Boolean, elapsed: Long): SafeLine = when {
        answered == RecorderServiceImpl.VOIP_ANSWERED -> SafeLine.of(VoipLines.HOLD_WHY_ANSWERED)
        ringAnswered -> SafeLine.of(VoipLines.HOLD_WHY_RING_ANSWERED)
        elapsed >= VoipAnswerHold.MAX_HOLD_MS -> SafeLine.of(VoipLines.HOLD_WHY_HELD_LONG, Arg.seconds(elapsed / 1000))
        answered == null -> SafeLine.of(VoipLines.HOLD_WHY_NO_ANSWER_GIVEN)
        answered == RecorderServiceImpl.VOIP_NO_TIMER -> SafeLine.of(VoipLines.HOLD_WHY_NO_TIMER)
        else -> SafeLine.of(VoipLines.HOLD_WHY_NO_NOTIFICATION, Arg.seconds(elapsed / 1000))
    }

    private fun answerName(answered: Int?): SafeLine = when (answered) {
        RecorderServiceImpl.VOIP_ANSWERED -> SafeLine.of(VoipLines.HOLD_HOST_ANSWERED)
        RecorderServiceImpl.VOIP_RINGING -> SafeLine.of(VoipLines.HOLD_HOST_RINGING)
        RecorderServiceImpl.VOIP_NO_TIMER -> SafeLine.of(VoipLines.HOLD_HOST_NO_TIMER)
        RecorderServiceImpl.VOIP_NO_NOTIFICATION -> SafeLine.of(VoipLines.HOLD_HOST_NO_NOTIFICATION)
        null -> SafeLine.of(VoipLines.HOLD_HOST_NOTHING)
        else -> SafeLine.of(VoipLines.HOLD_HOST_CODE, Arg.status(answered))
    }
}
