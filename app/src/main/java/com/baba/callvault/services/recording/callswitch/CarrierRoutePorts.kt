/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callswitch

import android.content.Context
import android.media.AudioManager
import com.baba.callvault.data.voip.VoipCallApps
import com.baba.callvault.server.FarSrc
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.SwitchCode
import com.baba.callvault.server.SwitchReply
import com.baba.callvault.services.recording.WifiCallRoute
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine
import java.util.concurrent.atomic.AtomicInteger

/**
 * The real world of one carrier call's route (G02-D3 r2): reads on `cv-route`, binder calls to the recorder (level-gated, sequenced, bounded by the binder),
 * typed always-on lines, and the loud notice posted by [showNotice] on the main thread.
 *
 * What it cannot read yet, it says so and never guesses: the per-channel far runs are not published by the recorder (liveZeroRunsMs has two values), so
 * [readInputs] answers RUNS_UNSUPPORTED and the decision stays put (ROUTE_RUNS_UNSUPPORTED), owed with the recorder's run publication.
 * [callToken] is the open handoff's token of THIS call (the engine's, 0 when none is open): the recorder refuses 0 (REFUSED_NO_TOKEN) and a token of an earlier
 * call (REFUSED_STALE_CALL), and either answer is a refused switch here, never a done one.
 */
internal class CarrierRoutePorts(
    private val app: Context,
    private val voipSettingOn: () -> Boolean,
    private val engineCanSwitch: () -> Boolean,
    private val callToken: () -> Long,
    private val showNotice: (Int) -> Unit,
    /** "Record Wi-Fi calls with both sides" (D3-1): off means the far side is not reached and a lost one is declared with the setting named. */
    private val bothSidesOn: () -> Boolean = { true },
    /** Where the typed lines go: the call decisions section of the report. A test passes its own. */
    private val sink: (SafeLine) -> Unit = { CallEndLog.decision(app, it) },
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
) : RoutePorts {
    private val seq = AtomicInteger(0)
    private var inCallSeen = false
    private var lastMode = Int.MIN_VALUE
    private var modeEpoch = 0
    private var startTold = false
    private var lastNearLogged: NearKnowledge? = null

    /** The carrier uid set, read once per call on `cv-route` (PackageManager), sent with every probe and switch and told once in the report (V-1). Null = unreadable. */
    private val uids: CarrierUidSet? by lazy {
        runCatching { CarrierUidSources.read(app, appCallCandidateUids()) }.getOrNull()
    }

    /** The uids of the apps the user's app-call list knows (seen or seeded calling apps): never the carrier. A package that cannot be resolved adds nothing. */
    private fun appCallCandidateUids(): Set<Int> {
        val pm = app.packageManager
        return (VoipCallApps.seen(app) + VoipCallApps.seeds(app)).mapNotNull { pkg -> runCatching { pm.getApplicationInfo(pkg, 0).uid }.getOrNull() }.toSet()
    }

    override fun nowMs() = clock()

    /** A probe, a check and a switch to the sink carry the uid set after a `;` (design §2.3); without it the recorder treats every player as foreign. */
    private fun targetOf(name: String): String = if (name == "SINK") uids?.let { "SINK;" + it.encode() } ?: name else name

    private fun ask(name: String, flags: Int): SwitchReply? {
        val target = targetOf(name)
        val svc = RecorderConnection.service ?: return null
        val level = runCatching { svc.recorderApiLevel() }.getOrNull()
        CallSwitchLevelGate.refusal(level)?.let { line(CallSwitchLog.levelGate(it)); return null }
        return SwitchReply.parse(runCatching { svc.switchCallSource(target, callToken(), seq.incrementAndGet(), flags) }.getOrNull())
    }

    private fun line(l: SafeLine) { sink(l) }

    override fun readInputs(state: RouteState, probe: ProbeState): RouteInputs {
        if (!startTold) { startTold = true; logStart(); uids?.let { line(CallSwitchLog.carrierUids(it)) } }
        val (raw, _) = WifiCallRoute.snapshot(app, false, voipSettingOn(), 0L)
        if (raw.mode == AudioManager.MODE_IN_CALL) inCallSeen = true
        if (raw.mode != lastMode) {
            lastMode = raw.mode; modeEpoch++
            line(CallSwitchLog.modeChange(when (raw.mode) {
                AudioManager.MODE_IN_CALL -> CallSwitchLog.ModeLabel.IN_CALL
                AudioManager.MODE_IN_COMMUNICATION -> CallSwitchLog.ModeLabel.IN_COMMUNICATION
                AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE -> CallSwitchLog.ModeLabel.NOT_A_CALL
                else -> CallSwitchLog.ModeLabel.UNKNOWN
            }, modeEpoch))
        }
        val mode = when (raw.mode) {
            AudioManager.MODE_IN_CALL -> ModeKind.IN_CALL
            AudioManager.MODE_IN_COMMUNICATION -> ModeKind.IN_COMMUNICATION
            AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE -> ModeKind.NOT_A_CALL
            else -> ModeKind.UNKNOWN
        }
        // The user's opt-out comes first: with it off the recorder is not even asked, and a lost far side is declared with the setting named (D3-1).
        val mix = if (!bothSidesOn()) MixAnswer.USER_OFF else if (mode != ModeKind.IN_COMMUNICATION) MixAnswer.UNKNOWN else when (ask("SINK", FLAG_CHECK)?.code) {
            SwitchCode.READY -> MixAnswer.READY
            SwitchCode.MIX_NOT_ARMED -> MixAnswer.NOT_ARMED
            SwitchCode.MIX_TOO_LATE -> MixAnswer.TOO_LATE
            SwitchCode.MIX_UNAVAILABLE -> MixAnswer.UNAVAILABLE
            else -> MixAnswer.UNKNOWN
        }
        val near = NearKnowledge.RUNS_UNSUPPORTED
        if (near != lastNearLogged) { lastNearLogged = near; CallSwitchLog.nearLineOf(near)?.let { line(it) } }
        return RouteInputs(
            nowMs = clock(), managedCall = if (raw.managedCall) CallRead.UP else CallRead.DOWN, mode = mode, modeEpoch = modeEpoch, inCallSeenFirst = inCallSeen,
            voiceCommPlayerExists = raw.voiceCallPlayers > 0, appCallHeld = raw.appCallHeld, mix = mix, engineCanSwitch = engineCanSwitch(),
            near = near, vcFarRunMs = 0L, sinkFarRunMs = 0L, vcFarHasRecentSound = false, probe = probe,
        )
    }

    override fun probe(): ProbeState = when (ask("SINK", FLAG_PROBE)?.code) {
        SwitchCode.HEARD -> ProbeState.HEARD
        SwitchCode.SILENT -> ProbeState.SILENT
        SwitchCode.APP_VC_PLAYER -> ProbeState.APP_VC_PLAYER
        else -> ProbeState.UNAVAILABLE
    }

    override fun switchTo(far: FarChoice): SwitchResult {
        val r = ask(if (far == FarChoice.SINK) "SINK" else "VC_FAR", 0) ?: return SwitchResult.UNKNOWN
        return if (r.code == SwitchCode.OK && r.far == (if (far == FarChoice.SINK) FarSrc.SINK else FarSrc.VC_FAR)) SwitchResult.OK else SwitchResult.REFUSED
    }

    override fun closeCandidate() { ask("VC_FAR", FLAG_CANDIDATE_CLOSE) }

    override fun declare(decision: RouteDecision, lostMs: Long, switches: Int) {
        line(CallSwitchLog.failed(decision, lostMs, switches))
        val key = decision.blockedBy ?: decision.reason
        showNotice(
            when (key) {
                RouteReason.NO_SIDE_NO_MIC -> com.baba.callvault.R.string.wifi_call_not_recorded
                // Only the user's own setting keeps the far side away: the notice says which one, so the way out is one tap.
                RouteReason.USER_OFF -> com.baba.callvault.R.string.wifi_call_one_sided_setting_off
                else -> com.baba.callvault.R.string.wifi_call_one_sided
            },
        )
    }

    override fun logProbe(result: ProbeState, why: RouteReason?, count: Int) { line(CallSwitchLog.probeResult(result, why, count)) }
    override fun logSwitchDone(to: FarChoice, gapMs: Long) {
        // The proof and the far gate are the takeover's and the relay's to say; until they report here the line says NOT_NEEDED / NOT_RUN, never PASS.
        line(CallSwitchLog.switchDone(to, gapMs, CallSwitchLog.ProofLabel.NOT_NEEDED, CallSwitchLog.GateLabel.NOT_RUN))
    }
    override fun logSummary(summary: CallSummary) { line(CallSwitchLog.summary(summary)) }

    /** The call's first line (V-1, V-6): the gate flag, the recorder level and the voice network class. Told by the first read, on `cv-route`. */
    private fun logStart() {
        val level = RecorderConnection.service?.let { runCatching { it.recorderApiLevel() }.getOrNull() }
        val net = when (WifiCallRoute.voiceNetworkClass(app)) { "IWLAN" -> CallSwitchLog.VoiceNet.IWLAN; "UNKNOWN" -> CallSwitchLog.VoiceNet.UNKNOWN; else -> CallSwitchLog.VoiceNet.MOBILE }
        line(CallSwitchLog.callStart(CallSwitchEnable.isOn(), level, net))
    }

    override fun logStay(decision: RouteDecision) { line(CallSwitchLog.stay(decision)) }
    override fun logSwitched(to: FarChoice, decision: RouteDecision, used: Int) { line(CallSwitchLog.switched(to, decision, used)) }

    private companion object {
        const val FLAG_CHECK = 1; const val FLAG_PROBE = 2; const val FLAG_CANDIDATE_CLOSE = 16
    }
}
