/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallSwitchLines as L

/** Builds the typed always-on lines of #393 (design r1.1 §3.2 step 1, §4.2a, §4.5). No free text: closed enums, counts, durations and flags only. */
object CallSwitchLog {
    private fun n(v: Long): Arg = Arg.count(v.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())

    fun carrierUids(set: CarrierUidSet) = SafeLine.of(L.CARRIER_UIDS, Arg.count(set.uids.size), Arg.flag(set.imsFound))
    fun stay(d: RouteDecision) = SafeLine.of(L.ROUTE_STAY, Arg.code(d.reason), Arg.code(d.blockedBy ?: RouteReason.FAR_NOT_LOST))
    fun switched(to: FarChoice, d: RouteDecision, used: Int) = SafeLine.of(L.ROUTE_SWITCH, Arg.code(to), Arg.code(d.reason), Arg.count(used))
    fun failed(d: RouteDecision, lostMs: Long, switches: Int) = SafeLine.of(L.ROUTE_FAILED, Arg.code(d.reason), Arg.code(d.blockedBy ?: d.reason), n(lostMs), Arg.count(switches))
    fun sinkClosed(why: SinkPrivacyGuard.CloseReason, zeroed: Int, held: Int) = SafeLine.of(L.SINK_CLOSED, Arg.code(why), Arg.count(zeroed), Arg.count(held))

    fun nearTest(r: NearResult): SafeLine = when (r) {
        is NearResult.LiveIsFar -> SafeLine.of(L.NEAR_TEST, Arg.code(NearLabel.LIVE_IS_FAR), Arg.count((r.r * 100).toInt()), Arg.ms(r.lagMs.toLong()))
        is NearResult.LiveIsNear -> SafeLine.of(L.NEAR_TEST, Arg.code(NearLabel.LIVE_IS_NEAR), Arg.count((r.r * 100).toInt().coerceAtLeast(0)), Arg.ms(r.lagMs.toLong()))
        is NearResult.Unsure -> SafeLine.of(L.NEAR_TEST, Arg.code(NearLabel.UNSURE), Arg.count(((r.r ?: 0.0) * 100).toInt().coerceAtLeast(0)), Arg.ms((r.lagMs ?: 0).toLong()))
        is NearResult.Unknown -> SafeLine.of(L.NEAR_TEST_UNKNOWN, Arg.code(if (r.why == "SPEAKER") NearLabel.SPEAKER else NearLabel.ROUTE_UNREADABLE))
    }

    fun compositeOffset(near: SideSource, far: SideSource, offsetMs: Long, driftPpm: Double, slotsNear: Int, slotsFar: Int) =
        SafeLine.of(L.COMPOSITE_OFFSET, Arg.code(near), Arg.code(far), Arg.ms(offsetMs), Arg.count(driftPpm.toInt().coerceIn(0, 1_000_000)), Arg.count(slotsNear), Arg.count(slotsFar))

    fun clockStep(ms: Long) = SafeLine.of(L.CLOCK_STEP, Arg.ms(ms))
    fun k2Shift(ms: Long, measured: Boolean) = SafeLine.of(L.K2_SHIFT, Arg.ms(ms), Arg.flag(measured))
    fun timestampUnavailable() = SafeLine.of(L.TS_UNAVAILABLE)

    /** [failedMask]: bit i set when term i of [ShippedClearance.terms] was false, so a field report shows which term failed. */
    fun micClearance(c: ShippedClearance) = SafeLine.of(L.MIC_CLEARANCE, Arg.flag(c.cleared), Arg.count(c.terms.withIndex().sumOf { (i, t) -> if (t.second) 0 else 1 shl i }))

    fun sourceSpan(s: SourceSpan) = SafeLine.of(L.SOURCE_SPAN, Arg.code(s.far), Arg.code(s.near), Arg.code(s.nearBasis), Arg.ms(s.toMs - s.fromMs))
    fun verdict(v: SegmentVerdict): SafeLine = when (v) {
        SegmentVerdict.Ok -> SafeLine.of(L.VERDICT_SPAN, Arg.code(VerdictLabel.OK), Arg.count(0), Arg.code(SegmentVerdict.Side.FAR), Arg.ms(0))
        is SegmentVerdict.Failed -> SafeLine.of(L.VERDICT_SPAN, Arg.code(VerdictLabel.FAILED), Arg.count(v.index), Arg.code(v.side), Arg.ms(v.ms))
        is SegmentVerdict.Unknown -> SafeLine.of(L.VERDICT_SPAN, Arg.code(VerdictLabel.UNKNOWN), Arg.count(v.index), Arg.code(SegmentVerdict.Side.FAR), Arg.ms(0))
    }

    // --- the tester's report (owner decision 2026-12-03: V-checks answered from the debug report only). Closed codes, counts, durations, flags. Never a uid, package, SSID or path.
    enum class VoiceNet { IWLAN, MOBILE, UNKNOWN }
    enum class ModeLabel { IN_CALL, IN_COMMUNICATION, NOT_A_CALL, UNKNOWN }
    enum class ProofLabel { NOT_NEEDED, PROVEN, UNPROVEN }
    enum class GateLabel { PASS, FAIL, PENDING, NOT_RUN }
    enum class NearWhy { LEARNED_MAP, CORRELATED, RUNS_UNSUPPORTED, SPEAKER, ROUTE_UNREADABLE, UNSURE, MIXED_OR_MONO, NO_MAP }
    enum class MicPath { SHIPPED_ROW, DEVICE_CLEARED, REFUSED_NOT_CLEARED, REFUSED_TERM, UNPROVEN, WOULD_MUTE, OPENED }
    enum class ShapeLabel { SEPARATED, MIXED, UNKNOWN }

    /** The gate flag state, the recorder's level (null = unreadable, logged as 0) and the voice network class, at the start of a carrier call (V-1, V-6). */
    fun callStart(gateOn: Boolean, level: Int?, net: VoiceNet) = SafeLine.of(L.CALL_START, Arg.flag(gateOn), Arg.count(level ?: 0), Arg.code(net))
    fun modeChange(mode: ModeLabel, epoch: Int) = SafeLine.of(L.MODE_CHANGE, Arg.code(mode), Arg.count(epoch))
    fun probeResult(result: ProbeState, why: RouteReason?, count: Int) = SafeLine.of(L.PROBE_RESULT, Arg.code(result), Arg.code(why ?: RouteReason.PROBE_NEEDED), Arg.count(count))
    fun switchDone(to: FarChoice, gapMs: Long, proof: ProofLabel, gate: GateLabel) = SafeLine.of(L.SWITCH_DONE, Arg.code(to), n(gapMs), Arg.code(proof), Arg.code(gate))
    fun nearDecision(basis: NearBasis, why: NearWhy) = SafeLine.of(L.NEAR_DECISION, Arg.code(basis), Arg.code(why))

    /** The near decision as the app sees it, for the knowledge it passes to the decision. States with no closed code (a test still to run, a lost near side, nothing known) say nothing here. */
    fun nearLineOf(k: NearKnowledge): SafeLine? = when (k) {
        NearKnowledge.MAP_LEARNED -> nearDecision(NearBasis.MAP, NearWhy.LEARNED_MAP)
        NearKnowledge.INFERRED_NEAR -> nearDecision(NearBasis.INFERRED, NearWhy.CORRELATED)
        NearKnowledge.RUNS_UNSUPPORTED -> nearDecision(NearBasis.INFERRED, NearWhy.RUNS_UNSUPPORTED)
        NearKnowledge.UNSURE -> nearDecision(NearBasis.INFERRED, NearWhy.UNSURE)
        NearKnowledge.MIXED_OR_MONO -> nearDecision(NearBasis.INFERRED, NearWhy.MIXED_OR_MONO)
        NearKnowledge.UNKNOWN -> nearDecision(NearBasis.INFERRED, NearWhy.NO_MAP)
        NearKnowledge.NEAR_TEST_NEEDED, NearKnowledge.NEAR_LOST -> null
    }
    fun micPath(path: MicPath, why: RouteReason?) = SafeLine.of(L.MIC_PATH, Arg.code(path), Arg.code(why ?: RouteReason.NO_SIDE_NO_MIC))
    fun sinkPrivacy(why: SinkPrivacyGuard.CloseReason, zeroedMs: Long) = SafeLine.of(L.SINK_PRIVACY, Arg.code(why), n(zeroedMs))

    /** ONE line per call (grep CALLSWITCH "summary"): what a tester's report is read from. */
    fun summary(s: CallSummary) = SafeLine.of(
        L.CALL_SUMMARY, Arg.count(s.segments), Arg.count(s.swaps), Arg.count(s.probes), Arg.count(s.failures), n(s.maxOffsetMs), Arg.code(s.shape), Arg.code(s.verdict), Arg.code(s.gate),
    )

    /** The loopback policy's arm state at each arm point (D3-1): the reason it is wanted or not, and whether the recorder did what was asked. Outside any call. */
    fun armState(why: com.baba.callvault.services.recording.LoopbackArmPolicy.Why, ok: Boolean) = SafeLine.of(L.ARM_STATE, Arg.code(why), Arg.flag(ok))

    /** VOICE_CALL's own channel peaks (0 to 32768) over [windowMs], at the start and every 10 s (V-1). Closed code, counts, a duration. */
    fun vcLevels(whenWord: LevelsWhen, peak0: Long, peak1: Long, windowMs: Long) = SafeLine.of(L.VC_LEVELS, Arg.code(whenWord), n(peak0), n(peak1), n(windowMs))

    /** Where a route line goes: the call's decisions file, but the ten-second level lines only to the shared one (BabApps #701), which they would otherwise fill. */
    fun write(context: android.content.Context, line: SafeLine) =
        if (isRepeatedLevels(line)) com.baba.callvault.system.diagnostics.CallEndLog.record(context, line) else com.baba.callvault.system.diagnostics.CallEndLog.decision(context, line)

    internal fun isRepeatedLevels(line: SafeLine): Boolean = line.template == L.VC_LEVELS && line.render().contains(LevelsWhen.EVERY.name)

    /** The recorder's answer to a switch that did not happen: the ask it was given to and its code, [NoAnswer.NO_ANSWER] when none came (BabApps #701). */
    internal fun switchRefused(to: FarChoice, result: SwitchResult, step: SwitchStep, code: com.baba.callvault.server.SwitchCode?) =
        SafeLine.of(L.SWITCH_REFUSED, Arg.code(to), Arg.code(result), Arg.code(step), Arg.code(code ?: NoAnswer.NO_ANSWER))
    fun switchThrew(to: FarChoice, failure: Throwable) = SafeLine.of(L.SWITCH_THREW, Arg.code(to), Arg.failure(failure))

    /** How far a switch got: refused by the app before any ask, the candidate's open, its selection, or the takeover of a handoff call. */
    enum class SwitchStep { NOT_ASKED, OPEN, SELECT, TAKEOVER }
    enum class NoAnswer { NO_ANSWER }

    fun farPlayer(cls: CarrierUidSet.PlayerClass, players: Long) = SafeLine.of(L.FAR_PLAYER, Arg.code(cls), n(players))
    fun nearTestNotRun() = SafeLine.of(L.NEAR_TEST_UNKNOWN, Arg.code(NearLabel.NOT_RUN))

    fun levelGate(why: LevelGateReason) = SafeLine.of(L.LEVEL_GATE, Arg.code(why))

    enum class NearLabel { LIVE_IS_FAR, LIVE_IS_NEAR, UNSURE, SPEAKER, ROUTE_UNREADABLE, NOT_RUN }
    enum class LevelsWhen { START, EVERY }
    enum class VerdictLabel { OK, FAILED, UNKNOWN }
}

/** Why the app sent nothing of #393 to the recorder (the enable gate, an old recorder, or an unreadable level). */
enum class LevelGateReason { DISABLED_BUILD, RECORDER_OLD, LEVEL_UNREADABLE }

/** The app's one gate for every #393 recorder call (L4): nothing is sent to a recorder below level 4, to an unreadable level, or from a build with the feature off. */
object CallSwitchLevelGate {
    /** Null = allowed. [level] is null when it could not be read: that is OLD, never OK. */
    fun refusal(level: Int?, buildOn: Boolean = CallSwitchEnable.isOn()): LevelGateReason? = when {
        !buildOn -> LevelGateReason.DISABLED_BUILD
        level == null -> LevelGateReason.LEVEL_UNREADABLE
        level < SwitchThresholds.MIN_RECORDER_LEVEL -> LevelGateReason.RECORDER_OLD
        else -> null
    }
}

/** What the end-of-call summary line says (design r2 §tester reading guide). Built by the orchestrator from its own counters; offsets come from the recorder when it publishes them. */
data class CallSummary(
    val segments: Int, val swaps: Int, val probes: Int, val failures: Int, val maxOffsetMs: Long,
    val shape: CallSwitchLog.ShapeLabel, val verdict: CallSwitchLog.VerdictLabel, val gate: CallSwitchLog.GateLabel,
)
