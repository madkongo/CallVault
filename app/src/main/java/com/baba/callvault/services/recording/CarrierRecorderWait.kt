/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.CallStartBudget
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine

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
class CarrierRecorderWait @LegacyAlwaysOnLine constructor(
    private val budget: CallStartBudget,
    private val line: () -> Line,
    private val newCallAnnounced: () -> Boolean,
    private val bringUp: (CallStartBudget) -> Boolean,
    private val connected: () -> Boolean,
    private val nudged: () -> Boolean,
    private val gate: () -> String?,
    private val clock: () -> Long,
    private val sleep: (Long) -> Unit,
    private val log: (String) -> Unit,
    private val onWaiting: (Boolean) -> Unit = {},
) {

    enum class Line { OFFHOOK, RINGING, IDLE, UNREAD }

    sealed class Outcome {
        /** Not entered: today's outcome (the error notice). */
        data class NotEntered(val reason: String) : Outcome()

        /**
         * The recorder came up while the call was up and the gate was open: start late now. [sinceStartMs] counts from the
         * accepted START (about the call's off-hook), for the "came up N s into the call" line.
         */
        data class Recovered(val waitedMs: Long, val attempts: Int, val sinceStartMs: Long) : Outcome()

        /** The wait ended with nothing recorded (Q25: today's notice, with [reason]). */
        data class Ended(val reason: String, val waitedMs: Long, val attempts: Int) : Outcome()
    }

    fun awaitRecorder(): Outcome {
        budget.endReason()?.let { return Outcome.NotEntered("the start already ended ($it)") }
        val first = guarded(Line.UNREAD) { line() }
        if (first != Line.OFFHOOK) return Outcome.NotEntered("the call state reads ${first.name.lowercase()}, not off-hook")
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
        log("carrier wait: entered (every path failed; the call is off-hook)")
        while (true) {
            val now = clock()
            budget.endReason()?.let { return Outcome.Ended(it, now - start, attempts) }
            if (newCallAnnounced()) return Outcome.Ended("a new call was announced", now - start, attempts)
            when (guarded(Line.UNREAD) { line() }) {
                Line.IDLE -> {
                    unreadSince = -1L
                    if (idleSince < 0) idleSince = now
                    else if (now - idleSince >= IDLE_DEBOUNCE_MS) return Outcome.Ended("the call is over", now - start, attempts)
                }
                Line.UNREAD -> {
                    idleSince = -1L
                    if (unreadSince < 0) unreadSince = now
                    val unreadDeadline = unreadSince + UNREAD_CAP_MS
                    if (now >= unreadDeadline) return Outcome.Ended("the call state was unreadable for 10 min", now - start, attempts)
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
                    log("carrier wait: the recorder went away while the late start was held; back to the retry schedule")
                } else if (now - gateReadAt >= GATE_REREAD_MS) {
                    // R2-L2: once a second, not every turn: the gate reads Telecom, the audio mode and the settings.
                    gateReadAt = now
                    if (lateStartBlock() == null) {
                        log("carrier wait: the late-start gate opened")
                        return Outcome.Recovered(now - start, attempts, now - budget.startedAtMs)
                    }
                }
            }
            if (now >= nextAttemptAt || connectedNow || guarded(false) { nudged() }) {
                attempts++
                val up = guarded(false) { bringUp(budget.renewed(now)) }
                val after = clock()
                nextAttemptAt = after + retryDelayMs(attempts)
                log("carrier wait: attempt $attempts: recorder ${if (up) "up" else "not up"}")
                if (up) {
                    val block = lateStartBlock() ?: return Outcome.Recovered(after - start, attempts, after - budget.startedAtMs)
                    log("carrier wait: recorder up but no late start yet: $block; the gate is re-read every second")
                    gateWatch = true
                    gateReadAt = after
                }
            }
            sleep(TURN_MS)
        }
    }

    /** Null when a late start may go ahead now; otherwise why not (read right before the start). */
    private fun lateStartBlock(): String? {
        budget.endReason()?.let { return it }
        if (newCallAnnounced()) return "a new call was announced"
        val now = guarded(Line.UNREAD) { line() }
        if (now != Line.OFFHOOK) return "the call state reads ${now.name.lowercase()}"
        return guarded<String?>("the late-start gate could not be read") { gate() }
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
