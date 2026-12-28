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

    /** A switch that did not happen: what the recorder answered, or what the ask [threw] (BabApps #701). */
    fun logSwitchRefused(to: FarChoice, result: SwitchResult, threw: Throwable?) {}
    fun logSummary(summary: CallSummary) {}

    /** The recorder's own composite records, already typed lines (offset, levels, sink, privacy, far players, ...), told at the call's end. */
    fun logLines(lines: List<com.baba.callvault.utils.safelog.SafeLine>) {}

    /** A line for the source spans and the end verdict (design §4.6). */
    fun logSpans(spans: List<SourceSpan>, verdict: SegmentVerdict) {}

    /** The spans of a call whose far source changed, for the details file's `callvault.sources[]`. Never called for a call that did not switch. */
    fun publishSources(spans: List<SourceSpan>) {}

    /** The last both-sides gate result the takeover told this route, for the summary line; NOT_RUN when none was. */
    fun gateLabel(): CallSwitchLog.GateLabel = CallSwitchLog.GateLabel.NOT_RUN
}

/**
 * The orchestration of #393 (design W5-G02-D3 r1.1 §1a, §3): one [tick] per second and on every mode event, on `cv-route`, the only writer of the route state.
 * Every tick ends in a stay (still counting toward the declaration), a probe, a switch, or ONE declared failure. A declared failure first deselects the sink,
 * then tells (so a failed call never keeps the sink), and the capture goes on.
 */
class RouteOrchestrator(private val ports: RoutePorts, initial: RouteState = RouteState()) {
    @Volatile var state: RouteState = initial
        private set
    private var probe: ProbeState = ProbeState.NOT_RUN
    private var lastTickMs: Long? = null
    @Volatile private var declaredFor: RouteReason? = null
    private var lastStay: RouteReason? = null
    @Volatile private var swaps = 0
    @Volatile private var failures = 0
    private var lastProbeWhy: RouteReason? = null

    /** When a non-final probe or switch answer is tried again (r5 H3); null while none waits. */
    private var retryAtMs: Long? = null

    /** The far source an UNKNOWN switch was asking for: the next CHECK's `far=` settles it (r5 H3). */
    private var unknownTo: FarChoice? = null

    // The spans of the file (design §4.6): one per far-source stretch, on the route's own clock from its first tick (a tick is about 1 s, so the edges are good to that).
    // Written on `cv-route`, read by the call's finish on another thread (r5 M2): every field the summary reads is volatile or a thread-safe collection.
    private val spans = java.util.concurrent.CopyOnWriteArrayList<SourceSpan>()
    @Volatile private var spanStartMs = 0L
    @Volatile private var spanFar = FarChoice.VC_FAR
    @Volatile private var spanFarZeroMs = 0L
    private var firstTickAtMs: Long? = null
    @Volatile private var lastNearChannel: Int? = null
    @Volatile private var lastNearBasis = NearBasis.MAP
    @Volatile private var lastTickAtMs = 0L

    /** Set when the call is over (told on the main thread at the stop): a tick still running tells the user nothing and changes nothing from then on (r5 M2). */
    @Volatile private var ended = false

    /** The call is over: no notice, no switch and no declaration from any tick that is still in flight. */
    fun markEnded() { ended = true }
    private val gateFailed = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var epochNow = 0

    /** The reason a failure was declared, once; null while none was. A second tick with the same reason says nothing again. */
    val declared: RouteReason? get() = declaredFor

    /** A gate fail after a forward switch: back to VOICE_CALL's far, and forward is barred until the mode changes (L2). */
    fun onForwardGateFailed(modeEpoch: Int) {
        val now = ports.nowMs()
        ports.closeCandidate()
        val result = ports.switchTo(FarChoice.VC_FAR)
        if (result == SwitchResult.OK && state.far == FarChoice.SINK) { closeSpanAt(FarChoice.VC_FAR); swaps++ }
        // The back switch counts toward the cap even when it was refused: the cap is what keeps a bad phone from flapping.
        state = state.afterForwardGateFail(modeEpoch, now)
        probe = ProbeState.NOT_RUN
        if (result != SwitchResult.OK) lastStay = null
    }

    /** Told from any thread (the relay's): the far-only gate after a swap failed. The route acts on it at its next tick, on `cv-route`, the only writer of the route state. */
    fun noteForwardGateFailed() { gateFailed.set(true) }

    /**
     * The one end-of-call line's content: segments = far-source spans (swaps + 1). The verdict is the per-span judge's when the call switched (worst span wins), else a declared failure says
     * FAILED and anything else is UNKNOWN, never OK by default. [maxOffsetMs] is the composite's largest reported offset, 0 when it reported none.
     */
    fun summary(maxOffsetMs: Long = 0L): CallSummary {
        val closed = closedSpans()
        val swapsNow = swaps; val failuresNow = failures
        // No span (the user's channel was never read, so nothing can have switched) is no verdict, never an empty OK.
        val judged = if (swapsNow > 0 && closed.isNotEmpty()) SegmentVerdict.judge(closed) else null
        val verdict = when {
            judged is SegmentVerdict.Failed || failuresNow > 0 -> CallSwitchLog.VerdictLabel.FAILED
            judged is SegmentVerdict.Ok -> CallSwitchLog.VerdictLabel.OK
            else -> CallSwitchLog.VerdictLabel.UNKNOWN
        }
        return CallSummary(
            segments = swapsNow + 1, swaps = swapsNow, probes = state.probesUsed, failures = failuresNow, maxOffsetMs = maxOffsetMs,
            shape = if (swapsNow > 0) CallSwitchLog.ShapeLabel.SEPARATED else CallSwitchLog.ShapeLabel.UNKNOWN, verdict = verdict, gate = runCatching { ports.gateLabel() }.getOrDefault(CallSwitchLog.GateLabel.NOT_RUN),
        )
    }

    /** The spans so far plus the open one, closed at the last tick. Empty when the user's channel was never known (nothing could have switched). */
    private fun closedSpans(): List<SourceSpan> {
        val near = lastNearChannel ?: return emptyList()
        val all = spans + span(near, spanStartMs, lastTickAtMs, spanFar, spanFarZeroMs)
        return all
    }

    private fun span(near: Int, from: Long, to: Long, far: FarChoice, farZero: Long) = SourceSpan(
        fromMs = from, toMs = maxOf(to, from), near = if (near == 0) SideSource.VC_CH0 else SideSource.VC_CH1,
        far = if (far == FarChoice.SINK) SideSource.SINK else if (near == 0) SideSource.VC_CH1 else SideSource.VC_CH0,
        nearBasis = lastNearBasis, farLongestZeroMs = farZero,
    )

    /**
     * The call's end: the recorder's own records (already lines) first, then each span and the end verdict, then the one summary line. [recorderLines] come from the composite's trace, read at
     * the end by the engine; [maxOffsetMs] is the largest offset among them.
     */
    fun finish(recorderLines: List<com.baba.callvault.utils.safelog.SafeLine> = emptyList(), maxOffsetMs: Long = 0L) {
        runCatching { if (recorderLines.isNotEmpty()) ports.logLines(recorderLines) }
        // One snapshot, taken inside the guard: a failure reading it loses the span lines, never the summary line (r5 M1).
        runCatching {
            val closed = closedSpans()
            if (swaps > 0 && closed.isNotEmpty()) {
                ports.logSpans(closed, SegmentVerdict.judge(closed))
                ports.publishSources(closed)
            }
        }
        runCatching { ports.logSummary(summary(maxOffsetMs)) }
    }

    fun tick() {
        if (ended) return
        // A far-only gate that failed after a swap (told by the relay): back to VOICE_CALL's far and forward is barred until the mode changes (L2). Acted on HERE, on the route's own thread.
        if (gateFailed.compareAndSet(true, false) && state.far == FarChoice.SINK) onForwardGateFailed(epochNow)
        val now = ports.nowMs()
        val tickMs = lastTickMs?.let { (now - it).coerceIn(0L, MAX_TICK_MS) } ?: 0L
        lastTickMs = now
        // r5 H3: a probe that heard nothing (SILENT), could not run (UNAVAILABLE) or a refused/unknown switch is not the answer for the rest of the call: it is asked again after a back-off, up to MAX_PROBES.
        retryAtMs?.let { if (now >= it && state.probesUsed < SwitchThresholds.MAX_PROBES) { probe = ProbeState.NOT_RUN; retryAtMs = null } }
        val inputs = runCatching { ports.readInputs(state, probe) }.getOrNull()
        inputs?.let { reconcile(it, now) }
        val (d, next) = if (inputs == null) CallSourceRoute.decideSafely(state, FALLBACK_INPUTS.copy(nowMs = now), tickMs) { _, _ -> throw IllegalStateException("inputs") }
        else CallSourceRoute.decideSafely(state, inputs, tickMs)
        state = next
        if (inputs != null) observeSpan(now, inputs)
        act(d, inputs)
    }

    /**
     * The route's belief follows the recorder's truth (r5 H3, §6.1): an UNKNOWN switch (a K1 whose answer came after the app's bound, a K2 whose reply was lost) is settled by the next CHECK.
     * Only the direction the UNKNOWN asked for is taken: a recorder that went back to VOICE_CALL's far on its own (a foreign player) is the decision's own case (back rule c).
     */
    private fun reconcile(i: RouteInputs, now: Long) {
        val to = unknownTo ?: return
        val truth = i.recorderFar ?: return
        if (truth != to) return // a recorder still opening answers its old far: kept until a matching answer or the retry (r6 R2-L1)
        unknownTo = null
        if (state.far == truth) return
        closeSpanAt(truth); swaps++
        state = state.afterSwitch(truth, now)
        probe = ProbeState.NOT_RUN; retryAtMs = null; lastStay = null
        runCatching { ports.logSwitched(truth, RouteDecision(if (truth == FarChoice.SINK) RouteAction.SWITCH_SINK else RouteAction.SWITCH_VC_FAR, RouteReason.RECONCILED), state.switchesUsed) }
    }

    /** The span in progress: its longest far zero run so far (the sink's run while the sink is selected), and the user's channel as the map told it. */
    private fun observeSpan(now: Long, i: RouteInputs) {
        if (firstTickAtMs == null) { firstTickAtMs = now; spanStartMs = 0L }
        lastTickAtMs = now - (firstTickAtMs ?: now)
        epochNow = i.modeEpoch
        i.nearChannel?.let { lastNearChannel = it; lastNearBasis = if (i.near == NearKnowledge.INFERRED_NEAR) NearBasis.INFERRED else NearBasis.MAP }
        spanFarZeroMs = maxOf(spanFarZeroMs, if (state.far == FarChoice.SINK) i.sinkFarRunMs else i.vcFarRunMs)
    }

    private fun act(d: RouteDecision, inputs: RouteInputs?) {
        if (ended) return
        when (d.action) {
            RouteAction.STAY -> if (d.reason != lastStay) { lastStay = d.reason; ports.logStay(d) }
            RouteAction.PROBE -> {
                state = state.afterProbe()
                probe = runCatching { ports.probe() }.getOrDefault(ProbeState.UNAVAILABLE)
                runCatching { ports.logProbe(probe, d.reason, state.probesUsed) }
                if (probe == ProbeState.SILENT || probe == ProbeState.UNAVAILABLE) retryAtMs = ports.nowMs() + SwitchThresholds.PROBE_RETRY_MS
                lastStay = null
            }
            RouteAction.SWITCH_SINK -> doSwitch(FarChoice.SINK, d)
            RouteAction.SWITCH_VC_FAR -> doSwitch(FarChoice.VC_FAR, d)
            RouteAction.DECLARE -> declare(d, inputs)
        }
    }

    private var refusalLines = 0

    private fun doSwitch(to: FarChoice, d: RouteDecision) {
        var threw: Throwable? = null
        val result = runCatching { ports.switchTo(to) }.onFailure { threw = it }.getOrDefault(SwitchResult.UNKNOWN)
        val now = ports.nowMs()
        when (result) {
            SwitchResult.OK -> { closeSpanAt(to); swaps++; runCatching { ports.logSwitchDone(to, 0L) }; state = state.afterSwitch(to, now); probe = ProbeState.NOT_RUN; retryAtMs = null; unknownTo = null; lastStay = null; ports.logSwitched(to, d, state.switchesUsed) }
            // A refused or unknown switch changed nothing we can rely on: the far source stays what it was, and it is tried again after a back-off (up to MAX_PROBES, the same bound as the probes). An UNKNOWN
            // one is also settled by the next CHECK: if the recorder says it did switch, the route follows it.
            SwitchResult.REFUSED, SwitchResult.UNKNOWN -> {
                probe = ProbeState.UNAVAILABLE; lastStay = null
                retryAtMs = ports.nowMs() + SwitchThresholds.PROBE_RETRY_MS
                if (result == SwitchResult.UNKNOWN) unknownTo = to
                // As many lines as there are probes in a call, so a refusal that repeats every tick is told and never floods.
                if (refusalLines < SwitchThresholds.MAX_PROBES) { refusalLines++; runCatching { ports.logSwitchRefused(to, result, threw) } }
            }
        }
    }

    /** The far source changed to [to]: the span that ran until now is closed and the next one starts at this tick. */
    private fun closeSpanAt(to: FarChoice) {
        val near = lastNearChannel
        if (near != null) spans += span(near, spanStartMs, lastTickAtMs, spanFar, spanFarZeroMs)
        spanStartMs = lastTickAtMs; spanFar = to; spanFarZeroMs = 0L
    }

    private fun declare(d: RouteDecision, inputs: RouteInputs?) {
        if (ended) return // the call is over: nothing is told after the hang-up (r5 M2)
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
