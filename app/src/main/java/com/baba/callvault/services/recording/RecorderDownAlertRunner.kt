/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines as K

/**
 * Drives [RecorderDownAlertPolicy] for the keep-alive service (review R1): reads the clock and the master switch,
 * dispatches POST and CLEAR, and writes each alert shown or cleared, with its cause, to the always-on log.
 *
 * Every Android dependency is passed in so the wiring is tested at a desk. Not thread-safe: the service calls it
 * from its watchdog thread only.
 */
class RecorderDownAlertRunner(
    private val isSwitchedOff: () -> Boolean,
    private val nowMs: () -> Long,
    /** Names the cause and its reason sentence; asked only when an alert is about to be posted. */
    private val describeCause: () -> Cause,
    /** Posts the alert with the reason sentence; returns whether it was actually shown. */
    private val post: (reason: String) -> Boolean,
    private val clear: () -> Unit,
    private val alwaysOnLog: (SafeLine) -> Unit,
    /** BabApps #554 C3: one loud notice per outage; null in the tests that do not look at it. */
    private val ledgerOf: () -> OutageNoticeLedger? = { null }, // built on first use: the service has no context at construction
) {
    /** [notice] goes to the log (as its name); [reason] is the localized sentence the user reads. */
    data class Cause(val notice: ReadinessNotice, val reason: String, val shizukuMode: Boolean)

    /** Why the keep-alive is ending; [word] prints the text the line has always carried. */
    enum class StopCause(val word: K) {
        SERVICE_DESTROYED(K.RD_STOP_DESTROYED),
        STOOD_DOWN_FOR_SHIZUKU(K.RD_STOP_SHIZUKU),
    }

    var state = RecorderDownAlertPolicy.State()
        private set

    /** One keep-alive tick. [alive] is whether the recorder answered. */
    fun onTick(alive: Boolean) {
        val now = nowMs()
        val switchedOff = isSwitchedOff()
        val step = RecorderDownAlertPolicy.step(state, alive, switchedOff, now)
        state = step.state
        val ledger = ledgerOf()
        if (alive) ledger?.onLive() else step.state.downSinceMs?.let { ledger?.outageStarted(it) }
        // Home reads it (G07-B §3.3): set when the alert is due, shown or not, cleared with it.
        if (step.action == RecorderDownAlertPolicy.Action.POST) RecorderDownState.alerted = true
        if (step.action == RecorderDownAlertPolicy.Action.CLEAR) RecorderDownState.alerted = false
        when (step.action) {
            RecorderDownAlertPolicy.Action.NONE -> Unit
            RecorderDownAlertPolicy.Action.POST -> {
                val cause = describeCause()
                val shown = post(cause.reason)
                ledger?.onEvent(OutageNoticeLedger.Kind.R1, now)
                val downForS = (now - (step.state.downSinceMs ?: now)) / 1000
                alwaysOnLog(
                    SafeLine.of(
                        K.RD_SHOWN, Arg.code(cause.notice), Arg.flag(cause.shizukuMode), Arg.seconds(downForS),
                        Arg.count(step.state.downTicks), Arg.flag(shown),
                    ),
                )
            }
            RecorderDownAlertPolicy.Action.CLEAR -> {
                clear()
                alwaysOnLog(SafeLine.of(if (switchedOff && !alive) K.RD_CLEARED_SWITCHED_OFF else K.RD_CLEARED_READY))
            }
        }
    }

    /**
     * The keep-alive is ending (destroyed): its alert has no one left to clear it,
     * so take it down now. A no-op when none is up.
     */
    fun onServiceStopping(why: StopCause) {
        val wasAlerted = state.alerted
        state = RecorderDownAlertPolicy.State()
        if (wasAlerted) RecorderDownState.alerted = false
        if (!wasAlerted) return
        clear()
        alwaysOnLog(SafeLine.of(K.RD_CLEARED_STOPPING, Arg.line(SafeLine.of(why.word))))
    }
}
