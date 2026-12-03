/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callswitch

/** The result of asking the recorder to change the far source (the reply's code, as the app sees it). */
enum class SwitchResult { OK, REFUSED, UNKNOWN }

/**
 * What the orchestrator needs from the world. Every call is bounded by its implementation; none of them stops the recording: a declared failure keeps the
 * capture running (D3-3), so there is deliberately no stop here.
 */
interface RoutePorts {
    fun nowMs(): Long

    /** Fresh reads for one decision. May take a moment (a dump, a PackageManager query): it runs on `cv-route`, never on the main thread. */
    fun readInputs(state: RouteState, probe: ProbeState): RouteInputs

    /** The far probe (handoff before K1) or the candidate check (direct). The caller counts it. */
    fun probe(): ProbeState

    /** Changes the far source. [FarChoice.SINK] may start the K1 takeover in handoff mode. */
    fun switchTo(far: FarChoice): SwitchResult

    /** CANDIDATE_CLOSE: deselect and close the sink. Never throws; idempotent. Called BEFORE the notice at every declared failure (R1-M3). */
    fun closeCandidate()

    /** The loud notice (main thread inside) and the typed always-on line. */
    fun declare(decision: RouteDecision, lostMs: Long, switches: Int)
    fun logStay(decision: RouteDecision)
    fun logSwitched(to: FarChoice, decision: RouteDecision, used: Int)

    /** Tester-report lines (V-rows). Defaults are no-ops so a world that cannot say something stays silent rather than guess. */
    fun logProbe(result: ProbeState, why: RouteReason?, count: Int) {}
    fun logSwitchDone(to: FarChoice, gapMs: Long) {}
    fun logSummary(summary: CallSummary) {}
}

/**
 * The orchestration of #393 (design W5-G02-D3 r1.1 §1a, §3): one [tick] per second and on every mode event, on `cv-route`, the only writer of the route state.
 * Every tick ends in a stay (still counting toward the declaration), a probe, a switch, or ONE declared failure. A declared failure first deselects the sink,
 * then tells (so a failed call never keeps the sink), and the capture goes on.
 */
class RouteOrchestrator(private val ports: RoutePorts, initial: RouteState = RouteState()) {
    var state: RouteState = initial
        private set
    private var probe: ProbeState = ProbeState.NOT_RUN
    private var lastTickMs: Long? = null
    private var declaredFor: RouteReason? = null
    private var lastStay: RouteReason? = null
    private var swaps = 0
    private var failures = 0
    private var lastProbeWhy: RouteReason? = null

    /** The reason a failure was declared, once; null while none was. A second tick with the same reason says nothing again. */
    val declared: RouteReason? get() = declaredFor

    /** A gate fail after a forward switch: back to VOICE_CALL's far, and forward is barred until the mode changes (L2). */
    fun onForwardGateFailed(modeEpoch: Int) {
        val now = ports.nowMs()
        ports.closeCandidate()
        val result = ports.switchTo(FarChoice.VC_FAR)
        // The back switch counts toward the cap even when it was refused: the cap is what keeps a bad phone from flapping.
        state = state.afterForwardGateFail(modeEpoch, now)
        probe = ProbeState.NOT_RUN
        if (result != SwitchResult.OK) lastStay = null
    }

    /** The one end-of-call line's content: segments = far-source spans (swaps + 1). Verdict/shape/gate come from the segment judge when it is wired; until then UNKNOWN, said as such. */
    fun summary(): CallSummary = CallSummary(
        segments = swaps + 1, swaps = swaps, probes = state.probesUsed, failures = failures, maxOffsetMs = 0L,
        shape = CallSwitchLog.ShapeLabel.UNKNOWN, verdict = if (failures > 0) CallSwitchLog.VerdictLabel.FAILED else CallSwitchLog.VerdictLabel.UNKNOWN, gate = CallSwitchLog.GateLabel.NOT_RUN,
    )

    fun finish() { runCatching { ports.logSummary(summary()) } }

    fun tick() {
        val now = ports.nowMs()
        val tickMs = lastTickMs?.let { (now - it).coerceIn(0L, MAX_TICK_MS) } ?: 0L
        lastTickMs = now
        val inputs = runCatching { ports.readInputs(state, probe) }.getOrNull()
        val (d, next) = if (inputs == null) CallSourceRoute.decideSafely(state, FALLBACK_INPUTS.copy(nowMs = now), tickMs) { _, _ -> throw IllegalStateException("inputs") }
        else CallSourceRoute.decideSafely(state, inputs, tickMs)
        state = next
        act(d, inputs)
    }

    private fun act(d: RouteDecision, inputs: RouteInputs?) {
        when (d.action) {
            RouteAction.STAY -> if (d.reason != lastStay) { lastStay = d.reason; ports.logStay(d) }
            RouteAction.PROBE -> {
                state = state.afterProbe()
                probe = runCatching { ports.probe() }.getOrDefault(ProbeState.UNAVAILABLE)
                runCatching { ports.logProbe(probe, d.reason, state.probesUsed) }
                lastStay = null
            }
            RouteAction.SWITCH_SINK -> doSwitch(FarChoice.SINK, d)
            RouteAction.SWITCH_VC_FAR -> doSwitch(FarChoice.VC_FAR, d)
            RouteAction.DECLARE -> declare(d, inputs)
        }
    }

    private fun doSwitch(to: FarChoice, d: RouteDecision) {
        val result = runCatching { ports.switchTo(to) }.getOrDefault(SwitchResult.UNKNOWN)
        val now = ports.nowMs()
        when (result) {
            SwitchResult.OK -> { swaps++; runCatching { ports.logSwitchDone(to, 0L) }; state = state.afterSwitch(to, now); probe = ProbeState.NOT_RUN; lastStay = null; ports.logSwitched(to, d, state.switchesUsed) }
            // A refused or unknown switch changed nothing we can rely on: the far source stays what it was, the next CHECK reconciles it, and the attempt is counted as a probe.
            SwitchResult.REFUSED, SwitchResult.UNKNOWN -> { probe = ProbeState.UNAVAILABLE; lastStay = null }
        }
    }

    private fun declare(d: RouteDecision, inputs: RouteInputs?) {
        val key = d.blockedBy ?: d.reason
        if (declaredFor == key) return
        declaredFor = key
        failures++
        // Step 0 of §3.2: the sink is deselected and closed FIRST, whatever the reason. A failed call never keeps the sink.
        runCatching { ports.closeCandidate() }
        val lost = maxOf(inputs?.vcFarRunMs ?: 0L, inputs?.sinkFarRunMs ?: 0L, if (d.reason == RouteReason.DECIDE_ERROR) state.decideErrorMs else 0L)
        runCatching { ports.declare(d, lost, state.switchesUsed) }
    }

    companion object {
        const val MAX_TICK_MS = 5_000L

        /** What a tick decides on when the inputs could not be read at all: nothing is known, so nothing switches and the throw counts toward the declaration. */
        val FALLBACK_INPUTS = RouteInputs(
            nowMs = 0L, managedCall = CallRead.UNKNOWN, mode = ModeKind.UNKNOWN, modeEpoch = 0, inCallSeenFirst = false, voiceCommPlayerExists = false,
            appCallHeld = false, mix = MixAnswer.UNKNOWN, engineCanSwitch = false, near = NearKnowledge.UNKNOWN, vcFarRunMs = 0L, sinkFarRunMs = 0L,
            vcFarHasRecentSound = false, probe = ProbeState.NOT_RUN,
        )
    }
}
