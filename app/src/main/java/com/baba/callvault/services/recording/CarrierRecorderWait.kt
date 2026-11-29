/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.CallStartBudget
import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogKeyed
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.LogTemplate

/**
 * W3-G06 §2.8 (#253): after every capture path and the local fallback failed, a phone call that is still up waits for the recorder
 * and starts late instead of being lost. Entered only where today's code throws, so ending a wait never loses a call today saves.
 *
 * The call-state source is the phone-call service's OWN session (R3-H1): the [budget] (a STOP, a newer START, STOPPED), plus a
 * STANDBY announcing a new call while waiting ([newCallAnnounced]). [line] is the device-wide `getCallState` read, the line check:
 * - entered only on OFFHOOK; no READ_PHONE_STATE reads UNREAD, which is not entered (today's error);
 * - IDLE read twice at least [IDLE_DEBOUNCE_MS] apart ends it (the cross-call end, R31-M1); one IDLE read does not;
 * - RINGING (a waiting call ringing over this one) keeps waiting (R31-L1);
 * - [UNREAD_CAP_MS] of unbroken UNREAD ends it.
 *
 * Retries ([bringUp] under a renewed budget) run at once, then +20, +40, +80 s, then every 120 s after the end of the previous one,
 * and at once when the recorder connects or the transport changes ([nudged]). A late start needs, read right before it: the
 * session live, no STANDBY since, OFFHOOK now, and an open [gate] (no app-call recording, no wide app-call read, Telecom reporting a
 * managed call; C1 and R31-L2).
 *
 * Runs on the start's IO thread. Times come from [clock] and waits go through [sleep] (no wall clock in tests).
 */
class CarrierRecorderWait(
    private val budget: CallStartBudget,
    private val line: () -> Line,
    private val newCallAnnounced: () -> Boolean,
    private val bringUp: (CallStartBudget) -> Boolean,
    private val connected: () -> Boolean,
    private val nudged: () -> Boolean,
    private val gate: () -> GateBlock?,
    private val clock: () -> Long,
    private val sleep: (Long) -> Unit,
    private val log: (SafeLine) -> Unit,
    private val onWaiting: (Boolean) -> Unit = {},
) {

    enum class Line(override val logKey: String) : LogKeyed {
        OFFHOOK("offhook"), RINGING("ringing"), IDLE("idle"), UNREAD("unread")
    }

    /** Why the late-start gate is shut (the wait's own closed list; each prints as the words it printed as a String). */
    enum class GateBlock(internal val word: LogTemplate) {
        APP_CALL_RECORDED(CallLines.WAIT_GATE_APP_CALL_RECORDED),
        LOOKS_LIKE_APP_CALL(CallLines.WAIT_GATE_LOOKS_LIKE_APP_CALL),
        TELECOM_NO_CALL(CallLines.WAIT_GATE_TELECOM_NO_CALL),
    }

    sealed class Outcome {
        /** Not entered: today's outcome (the error notice). */
        data class NotEntered(val reason: String, val why: Arg = CallWords.word(CallLines.WORD_EMPTY)) : Outcome()

        /**
         * The recorder came up while the call was up and the gate was open: start late now. [sinceStartMs] counts from the
         * accepted START (about the call's off-hook), for the "came up N s into the call" line.
         */
        data class Recovered(val waitedMs: Long, val attempts: Int, val sinceStartMs: Long) : Outcome()

        /** The wait ended with nothing recorded (Q25: today's notice, with [reason]). */
        data class Ended(val reason: String, val waitedMs: Long, val attempts: Int, val why: Arg = CallWords.word(CallLines.WORD_EMPTY)) : Outcome()
    }

    fun awaitRecorder(): Outcome {
        budget.endReason()?.let {
            val code = budget.endReasonCode()
            val why = if (code == null) CallWords.word(CallLines.WORD_EMPTY) else Arg.line(SafeLine.of(CallLines.WAIT_NOT_ENTERED_ENDED, CallWords.word(endWord(code))))
            return Outcome.NotEntered("the start already ended ($it)", why)
        }
        val first = guarded(Line.UNREAD) { line() }
        if (first != Line.OFFHOOK) return Outcome.NotEntered("the call state reads ${first.name.lowercase()}, not off-hook", Arg.line(SafeLine.of(CallLines.WAIT_NOT_ENTERED_STATE, Arg.code(first))))
        onWaiting(true)
        try {
            return loop()
        } finally {
            onWaiting(false)
        }
    }

    private fun loop(): Outcome {
        val start = clock()
        var nextAttemptAt = start
        var attempts = 0
        var idleSince = -1L
        var unreadSince = -1L
        var wasConnected = connected()
        // General M2: an attempt found the recorder up but the gate shut (a waiting call ringing, Telecom not yet managed). From then
        // on the gate is re-read every turn while the recorder stays connected, so the late start goes ahead on the turn it opens.
        var gateWatch = false
        var gateReadAt = Long.MIN_VALUE / 2
        log(SafeLine.of(CallLines.WAIT_ENTERED))
        while (true) {
            val now = clock()
            budget.endReason()?.let { return Outcome.Ended(it, now - start, attempts, budget.endReasonCode()?.let { c -> CallWords.word(endWord(c)) } ?: CallWords.word(CallLines.WORD_EMPTY)) }
            if (newCallAnnounced()) return Outcome.Ended("a new call was announced", now - start, attempts, CallWords.word(CallLines.WAIT_BLOCK_NEW_CALL))
            when (guarded(Line.UNREAD) { line() }) {
                Line.IDLE -> {
                    unreadSince = -1L
                    if (idleSince < 0) idleSince = now
                    else if (now - idleSince >= IDLE_DEBOUNCE_MS) return Outcome.Ended("the call is over", now - start, attempts, CallWords.word(CallLines.WAIT_END_CALL_OVER))
                }
                Line.UNREAD -> {
                    idleSince = -1L
                    if (unreadSince < 0) unreadSince = now
                    val unreadDeadline = unreadSince + UNREAD_CAP_MS
                    if (now >= unreadDeadline) return Outcome.Ended("the call state was unreadable for 10 min", now - start, attempts, CallWords.word(CallLines.WAIT_END_UNREADABLE))
                }
                Line.OFFHOOK, Line.RINGING -> {
                    idleSince = -1L
                    unreadSince = -1L
                }
            }
            val isConnected = guarded(false) { connected() }
            val connectedNow = isConnected && !wasConnected
            wasConnected = isConnected
            if (gateWatch) {
                if (!isConnected) {
                    gateWatch = false
                    log(SafeLine.of(CallLines.WAIT_RECORDER_WENT_AWAY))
                } else if (now - gateReadAt >= GATE_REREAD_MS) {
                    // R2-L2: once a second, not every turn: the gate reads Telecom, the audio mode and the settings.
                    gateReadAt = now
                    if (lateStartBlock() == null) {
                        log(SafeLine.of(CallLines.WAIT_GATE_OPENED))
                        return Outcome.Recovered(now - start, attempts, now - budget.startedAtMs)
                    }
                }
            }
            if (now >= nextAttemptAt || connectedNow || guarded(false) { nudged() }) {
                attempts++
                val up = guarded(false) { bringUp(budget.renewed(now)) }
                val after = clock()
                nextAttemptAt = after + retryDelayMs(attempts)
                log(SafeLine.of(CallLines.WAIT_ATTEMPT, Arg.count(attempts), CallWords.word(if (up) CallLines.WAIT_UP else CallLines.WAIT_NOT_UP)))
                if (up) {
                    val block = lateStartBlock() ?: return Outcome.Recovered(after - start, attempts, after - budget.startedAtMs)
                    log(SafeLine.of(CallLines.WAIT_UP_NO_LATE_START, block))
                    gateWatch = true
                    gateReadAt = after
                }
            }
            sleep(TURN_MS)
        }
    }

    /** Null when a late start may go ahead now; otherwise why not (read right before the start). */
    private fun lateStartBlock(): Arg? {
        budget.endReasonCode()?.let { return CallWords.word(endWord(it)) }
        if (newCallAnnounced()) return CallWords.word(CallLines.WAIT_BLOCK_NEW_CALL)
        val now = guarded(Line.UNREAD) { line() }
        if (now != Line.OFFHOOK) return Arg.line(SafeLine.of(CallLines.WAIT_BLOCK_STATE_READS, Arg.code(now)))
        return guarded<Arg?>(CallWords.word(CallLines.WAIT_GATE_UNREADABLE)) { gate()?.let { CallWords.word(it.word) } }
    }

    private fun endWord(r: CallStartBudget.EndReasonCode): LogTemplate = when (r) {
        CallStartBudget.EndReasonCode.STOP -> CallLines.WAIT_END_STOP
        CallStartBudget.EndReasonCode.NEW_CALL -> CallLines.WAIT_BLOCK_NEW_CALL
        CallStartBudget.EndReasonCode.NEWER_START -> CallLines.WAIT_END_NEWER_START
        CallStartBudget.EndReasonCode.SWITCHED_OFF -> CallLines.WAIT_END_SWITCHED_OFF
    }

    /**
     * Kotlin L1: a source that throws reads as [fallback]; an interrupt is never swallowed: its flag is set again, so the next
     * [sleep] ends the wait the way an interrupt always did.
     */
    private inline fun <T> guarded(fallback: T, read: () -> T): T = try {
        read()
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        fallback
    } catch (e: Exception) {
        fallback
    }

    companion object {
        const val TURN_MS = 250L

        /** R2-L2: how often a shut gate is re-read while the recorder is up (R31-L1's "next turn" at a 1 s grain). */
        const val GATE_REREAD_MS = 1_000L
        const val IDLE_DEBOUNCE_MS = 1_000L
        const val UNREAD_CAP_MS = 10L * 60L * 1_000L

        /** After attempt [n] (1-based): +20, +40, +80 s, then every 120 s. */
        fun retryDelayMs(n: Int): Long = when (n) {
            1 -> 20_000L
            2 -> 40_000L
            3 -> 80_000L
            else -> 120_000L
        }
    }
}
