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
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.CompositeSource
import com.baba.callvault.server.FarSrc
import com.baba.callvault.server.LiveCaptureZeroRun
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.SwitchCode
import com.baba.callvault.server.SwitchReply
import com.baba.callvault.services.recording.LiveZeroRunSource
import com.baba.callvault.services.recording.WifiCallRoute
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine
import java.util.concurrent.atomic.AtomicInteger

/** What a test replaces in the route's real world: its clock, its wait and the receiver's K1 request. Null members keep the real ones. */
internal class RouteSeams(val clock: (() -> Long)? = null, val pause: ((Long) -> Unit)? = null, val endSegment: ((String) -> Boolean)? = null)

/**
 * The real world of one carrier call's route (G02-D3 r2, joined in r4): reads on `cv-route`, binder calls to the recorder (level-gated, sequenced, bounded by the binder),
 * typed always-on lines, and the loud notice posted by [showNotice] on the main thread.
 *
 * The inputs are real: the six zero runs come from [readRuns] (in process first, else the recorder's), the user's channel from [nearChannel] (the learned map or the user's
 * override; null = unknown). EVERY ask that can lead to a switch carries `;near=<0|1>` and the carrier uid set, so the recorder's composite knows which channel is the user's
 * before it selects a sink. With the user's channel unknown nothing is switched (R1-3): the decision sees near UNKNOWN, the report says so, and [switchTo] refuses even if asked.
 *
 * A far-source change in a HANDOFF call goes through K1 (the segment end): [endSegment] asks the receiver for it, and the switch is OK only when the recorder's reply says the far
 * source is now the sink. In a DIRECT call the composite is already running in the recorder: the sink candidate is opened, then selected.
 * [callToken] is the call's token (the open handoff's, else the engine's direct token, 0 once released): the recorder refuses 0 (REFUSED_NO_TOKEN) and a token of an earlier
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
    private val sink: (SafeLine) -> Unit = { CallSwitchLog.write(app, it) },
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    /** The user's VOICE_CALL channel (0 or 1) from the learned map or the override; null = unknown. Blocking prefs read: `cv-route` only. */
    private val nearChannel: () -> Int? = { null },
    /** The six zero runs `[all, any, near, farSelected, farVoiceCall, farSink]`, NONE (-1) for one that is unknown. */
    private val readRuns: (Int) -> LongArray = LiveZeroRunSource::readSix,
    /** An open handoff owns this call's capture: a far-side change is K1. */
    private val isHandoffCall: () -> Boolean = { false },
    /** K1: asks the receiver to end the segment so the recorder takes the call over with this COMPOSITE source. False = refused (nothing changed). */
    private val endSegment: (String) -> Boolean = { false },
    /** Waits [ms] on this thread (`cv-route`); a test passes one that advances its own clock. */
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    /** Whether the speakerphone is on: echo fools the near test. Null = unreadable. */
    private val speakerOn: () -> Boolean? = { runCatching { app.getSystemService(AudioManager::class.java)?.isSpeakerphoneOn }.getOrNull() },
    /** Where the spans of a call that switched go, for the details file's `callvault.sources[]`. */
    private val publishSpans: (List<SourceSpan>) -> Unit = {},
    /** Whether the call is ACTIVE and not held right now (true counts, false does not, null = unreadable and counts). Blocking: `cv-route` only (r5 H1). */
    countsNow: () -> Boolean? = CallCountability::read,
    /** The number the route's requests continue from (a restarted route of the same call, r5 M6). */
    seqStart: Int = 0,
) : RoutePorts {
    private val countedRuns = CountedRuns(countsNow)
    private val seq = AtomicInteger(seqStart)

    /** The last request number sent: a restarted route continues from it. */
    val lastSeq: Int get() = seq.get()
    private var inCallSeen = false
    private var lastMode = Int.MIN_VALUE
    private var modeEpoch = 0
    private var startTold = false
    private var lastNearLogged: NearKnowledge? = null
    private var nearTestTold = false
    private var k1OffTold = false
    private var firstReadAtMs: Long? = null
    @Volatile private var lastInputs: RouteInputs? = null

    /** The route's last read (null before the first): what the shipped-route hand-over looks at. */
    fun lastRead(): RouteInputs? = lastInputs

    /** The recorder's own answer to this tick's mix check, before a handoff call's UNAVAILABLE stands in for it; null when it was not asked or did not answer (#695 review r1 M1). */
    @Volatile var lastCheckCode: SwitchCode? = null
        private set
    private var lastNearRunMs = LiveCaptureZeroRun.NONE
    private var lastSwitchGapMs = 0L
    private var lastSwitchWasK1 = false

    /** How far the last switch got and the recorder's last word on it, for [logSwitchRefused] only (BabApps #701); written and read on `cv-route`. */
    private var switchStep = CallSwitchLog.SwitchStep.NOT_ASKED
    private var switchCode: SwitchCode? = null

    private fun askStep(step: CallSwitchLog.SwitchStep, reply: SwitchReply?): SwitchReply? = reply.also { switchStep = step; switchCode = it?.code }

    /** The user's channel, resolved until it is known; a call's channel never changes (the learned map is written at a call's end). */
    private var nearCh: Int? = null

    private fun near(): Int? = nearCh ?: runCatching { nearChannel() }.getOrNull().also { nearCh = it }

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

    /**
     * What every recorder ask names (design §2.3): the kind, the user's channel and the carrier uid set (`SINK;near=1;uids=1000,1001;ims=1`). The channel is told on EVERY
     * ask once known, so the recorder's composite has it before any selection and publishes its per-channel runs. Unknown channel: the bare name (a CHECK still answers
     * the mix state; a switch is refused here before it is asked).
     */
    private fun targetOf(name: String): String {
        val n = near()
        return buildString {
            append(name)
            if (n != null) append(";near=").append(n)
            if (name == "SINK") uids?.let { append(';').append(it.encode()) }
        }
    }

    /**
     * One ask of the recorder, bounded (r5 Kotlin M4): the binder call runs under [BoundedCall] and the route waits at most [boundMs] (a probe: its own, longer bound). A recorder that does not
     * answer in time is a null reply (UNKNOWN to the caller), never a route that waits for ever; one wedged call keeps its slot, so the next ask is refused at once rather than piled up.
     */
    private fun ask(name: String, flags: Int, boundMs: Long = if (flags == FLAG_PROBE) SwitchThresholds.PROBE_APP_BOUND_MS else SwitchThresholds.ASK_APP_BOUND_MS): SwitchReply? {
        val target = targetOf(name)
        val svc = RecorderConnection.service ?: return null
        val level = runCatching { svc.recorderApiLevel() }.getOrNull()
        CallSwitchLevelGate.refusal(level)?.let { line(CallSwitchLog.levelGate(it)); return null }
        val token = callToken(); val number = seq.incrementAndGet()
        // A close has its own slot (r6 Kotlin M4): a wedged check or probe must never make a declared failure's CANDIDATE_CLOSE return at once without being sent.
        val slotName = if (flags == FLAG_CANDIDATE_CLOSE) BoundedName.ROUTE_ASK_CLOSE else BoundedName.ROUTE_ASK
        val outcome = BoundedCall.run(slotName, boundMs, log = ::line) { svc.switchCallSource(target, token, number, flags) }
        return SwitchReply.parse((outcome as? BoundedResult.Done)?.value)
    }

    private fun line(l: SafeLine) { sink(l) }

    override fun readInputs(state: RouteState, probe: ProbeState): RouteInputs {
        val now = clock()
        if (firstReadAtMs == null) firstReadAtMs = now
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
        val nearCh = near()
        // The user's opt-out comes first: with it off the recorder is not even asked, and a lost far side is declared with the setting named (D3-1).
        // Otherwise the recorder is asked on every tick that can matter: in the call mode that switches, while the sink is selected (a recorder that deselected it for a foreign
        // player says so in the reply's `far`), and once at the start so a direct composite is told the user's channel before anything else.
        val askNow = bothSidesOn() && (mode == ModeKind.IN_COMMUNICATION || state.far == FarChoice.SINK || (nearCh != null && !nearTold))
        val reply = if (askNow) ask("SINK", FLAG_CHECK) else null
        lastCheckCode = reply?.code
        if (reply != null && nearCh != null) nearTold = true
        // The takeover is off in 2.5.2 (TakeoverSwitch): K1 cannot end the segment, so the route cannot act on a handoff call. Saying so (UNAVAILABLE) hands the call to 2.5.1's own switch inside its window.
        val k1Off = isHandoffCall() && !com.baba.callvault.services.recording.handoff.TakeoverSwitch.isOn()
        if (k1Off && !k1OffTold) {
            k1OffTold = true // once per call: why the new route stood down for this handoff call (review rv-takeover-off r2)
            line(com.baba.callvault.services.recording.handoff.TakeoverLog.result(com.baba.callvault.services.recording.handoff.TakeoverResult.Skipped(com.baba.callvault.services.recording.handoff.SkipCode.SWITCHED_OFF)))
        }
        val mix = if (!bothSidesOn()) MixAnswer.USER_OFF else if (k1Off) MixAnswer.UNAVAILABLE else if (mode != ModeKind.IN_COMMUNICATION) MixAnswer.UNKNOWN else when (reply?.code) {
            SwitchCode.READY -> MixAnswer.READY
            SwitchCode.MIX_NOT_ARMED -> MixAnswer.NOT_ARMED
            SwitchCode.MIX_TOO_LATE -> MixAnswer.TOO_LATE
            SwitchCode.MIX_UNAVAILABLE -> MixAnswer.UNAVAILABLE
            else -> MixAnswer.UNKNOWN
        }
        // The recorder deselected the sink on its own (a foreign player, an unreadable list): the reply's far side is VOICE_CALL's while we think it is the sink (R1-M3).
        val foreign = state.far == FarChoice.SINK && reply?.far == FarSrc.VC_FAR
        val runs = if (nearCh == null) null else runCatching { readRuns(nearCh) }.getOrNull()
        val knowledge = nearKnowledgeOf(nearCh, runs)
        if (knowledge != lastNearLogged) { lastNearLogged = knowledge; CallSwitchLog.nearLineOf(knowledge)?.let { line(it) } }
        if (nearCh == null) tellNearTest()
        val nearRunRaw = runs?.getOrNull(2)?.takeIf { it >= 0 } ?: LiveCaptureZeroRun.NONE
        // r5 H1: a run counts only while the call is ACTIVE and not held (an unanswered ring-out or a far-side hold is not a lost far side).
        val vcFarRaw = runs?.getOrNull(4)?.takeIf { it >= 0 } ?: 0L
        val sinkFarRaw = runs?.getOrNull(5)?.takeIf { it >= 0 } ?: 0L
        // Read the call state only where the answer is used (r6 R2-H1): under IN_CALL / not a call no run declares or switches, so an ordinary carrier call costs no `call_state` fork.
        if (mode == ModeKind.IN_COMMUNICATION || state.far == FarChoice.SINK) countedRuns.refresh(now, vcFarRaw, sinkFarRaw, nearRunRaw)
        val vcFar = countedRuns.counted(vcFarRaw, now)
        val sinkFar = countedRuns.counted(sinkFarRaw, now)
        val nearRun = if (nearRunRaw >= 0) countedRuns.counted(nearRunRaw, now) else nearRunRaw
        lastNearRunMs = nearRun
        val inputs = RouteInputs(
            nowMs = now, managedCall = if (raw.managedCall) CallRead.UP else CallRead.DOWN, mode = mode, modeEpoch = modeEpoch, inCallSeenFirst = inCallSeen,
            voiceCommPlayerExists = raw.voiceCallPlayers > 0, appCallHeld = raw.appCallHeld, mix = mix, engineCanSwitch = engineCanSwitch(),
            near = knowledge, vcFarRunMs = vcFar, sinkFarRunMs = sinkFar,
            vcFarHasRecentSound = runs != null && runs.getOrNull(4)?.let { it in 0 until SwitchThresholds.VC_FAR_RECENT_SOUND_MS } == true,
            probe = probe, foreignPlayerSeen = foreign, nearChannel = nearCh,
            nearRunMs = nearRun.coerceAtLeast(0L),
            recorderFar = when (reply?.far) { FarSrc.SINK -> FarChoice.SINK; FarSrc.VC_FAR -> FarChoice.VC_FAR; null -> null },
        )
        lastInputs = inputs
        return inputs
    }

    @Volatile private var nearTold = false

    /** What the decision may know of the user's side: a learned or overridden channel with runs to read, no runs (an old recorder, no composite, a mono capture), or nothing (R1-3: no guess). */
    private fun nearKnowledgeOf(nearCh: Int?, runs: LongArray?): NearKnowledge = when {
        nearCh == null -> NearKnowledge.UNKNOWN
        runs == null || runs.size < 6 || (2..5).all { runs[it] < 0 } -> NearKnowledge.RUNS_UNSUPPORTED
        else -> NearKnowledge.MAP_LEARNED
    }

    /**
     * The near test (design §2.2, V-13) for a call whose map is unknown. The correlation needs the live channel's capture-time envelope, which exists in no process before K1, so
     * the only answers this world can give are the ones that need no envelope: the speaker route (echo fools the test) and an unreadable route are UNKNOWN for a stated reason;
     * an earpiece or headset call says NOT_RUN. Either way the near channel stays UNKNOWN and nothing is switched from it. Told once.
     */
    private fun tellNearTest() {
        if (nearTestTold) return
        nearTestTold = true
        val route = when (speakerOn()) { true -> CallRoute.SPEAKER; false -> CallRoute.EARPIECE_OR_HEADSET; null -> CallRoute.UNREADABLE }
        val answer = if (route == CallRoute.EARPIECE_OR_HEADSET) CallSwitchLog.nearTestNotRun()
        else CallSwitchLog.nearTest(NearTest.run(Envelope(0L, IntArray(0)), Envelope(0L, IntArray(0)), route))
        line(answer)
    }

    override fun probe(): ProbeState = when (ask("SINK", FLAG_PROBE)?.code) {
        SwitchCode.HEARD -> ProbeState.HEARD
        SwitchCode.SILENT -> ProbeState.SILENT
        SwitchCode.APP_VC_PLAYER -> ProbeState.APP_VC_PLAYER
        else -> ProbeState.UNAVAILABLE
    }

    override fun switchTo(far: FarChoice): SwitchResult {
        // R1-3: no decision on a guess. The decision never gets here with the user's channel unknown; a caller that does is refused, and asks nothing.
        switchStep = CallSwitchLog.SwitchStep.NOT_ASKED; switchCode = null
        if (near() == null) return SwitchResult.REFUSED
        lastSwitchWasK1 = false
        val started = clock()
        val result = if (far == FarChoice.SINK) toSink() else selectNow(FarChoice.VC_FAR)
        lastSwitchGapMs = clock() - started
        return result
    }

    /** One selection ask: OK only when the recorder says the far source is now what was asked. */
    private fun selectNow(far: FarChoice): SwitchResult {
        val r = askStep(CallSwitchLog.SwitchStep.SELECT, ask(if (far == FarChoice.SINK) "SINK" else "VC_FAR", 0)) ?: return SwitchResult.UNKNOWN
        return if (r.code == SwitchCode.OK && r.far == (if (far == FarChoice.SINK) FarSrc.SINK else FarSrc.VC_FAR)) SwitchResult.OK else SwitchResult.REFUSED
    }

    /**
     * The sink as the far source. The composite is asked first (a direct call has one from its start, and a handoff call after K1): the candidate is opened, then selected. A recorder with no
     * composite (REFUSED_NO_COMPOSITE) in a handoff call needs K1 first.
     */
    private fun toSink(): SwitchResult {
        val open = askStep(CallSwitchLog.SwitchStep.OPEN, ask("SINK", FLAG_CANDIDATE_OPEN)) ?: return SwitchResult.UNKNOWN
        return when (open.code) {
            SwitchCode.OK -> selectNow(FarChoice.SINK)
            SwitchCode.REFUSED_NO_COMPOSITE -> if (isHandoffCall()) takeOverWithComposite() else SwitchResult.REFUSED
            else -> SwitchResult.REFUSED
        }
    }

    /** K1: the segment ends, the recorder opens VOICE_CALL plus the sink and streams the whole call from there. OK when a reply names the sink as the far source before the app's bound. */
    private fun takeOverWithComposite(): SwitchResult {
        val n = near() ?: return SwitchResult.REFUSED
        val set = uids ?: return SwitchResult.REFUSED // the carrier set is unreadable: the recorder could not tell the carrier from another app
        if (!endSegment(CompositeSource.encode(n, set))) {
            line(com.baba.callvault.services.recording.handoff.TakeoverLog.result(com.baba.callvault.services.recording.handoff.TakeoverResult.Skipped(com.baba.callvault.services.recording.handoff.SkipCode.SWITCHED_OFF)))
            return SwitchResult.REFUSED
        }
        lastSwitchWasK1 = true
        val deadline = clock() + SwitchThresholds.K1_APP_BOUND_MS
        while (clock() < deadline) {
            pause(K1_POLL_MS)
            val r = askStep(CallSwitchLog.SwitchStep.TAKEOVER, ask("SINK", FLAG_CHECK, boundMs = (deadline - clock()).coerceIn(K1_POLL_MS, SwitchThresholds.ASK_APP_BOUND_MS)))
            if (r?.far == FarSrc.SINK && r.code != SwitchCode.REFUSED_NO_COMPOSITE) return SwitchResult.OK
        }
        return SwitchResult.UNKNOWN // the recorder may still be opening: the next CHECK reconciles it, and nothing is claimed
    }

    override fun closeCandidate() { ask("VC_FAR", FLAG_CANDIDATE_CLOSE) }

    override fun declare(decision: RouteDecision, lostMs: Long, switches: Int) {
        line(CallSwitchLog.failed(decision, lostMs, switches))
        val key = decision.blockedBy ?: decision.reason
        // Both of VOICE_CALL's channels at zero: the case K3 (the gated microphone) exists for. It is not run here (no build is cleared), and the report says which term of the shipped clearance failed.
        if (lastNearRunMs >= SwitchThresholds.DECLARE_MS) logNoNearSide(key)
        showNotice(
            when {
                // Neither side was recorded: not "only your side" (r5 M3).
                decision.reason == RouteReason.NO_SIDE_NO_MIC || key == RouteReason.NO_SIDE_NO_MIC -> com.baba.callvault.R.string.wifi_call_not_recorded
                // Only the user's own setting keeps the far side away: the notice says which one, so the way out is one tap.
                key == RouteReason.USER_OFF -> com.baba.callvault.R.string.wifi_call_one_sided_setting_off
                else -> com.baba.callvault.R.string.wifi_call_one_sided
            },
        )
    }

    private fun logNoNearSide(why: RouteReason) {
        val i = lastInputs ?: return
        val clearance = ShippedMicClearance().evaluate(
            ShippedInputs(
                managedCall = i.managedCall == CallRead.UP, msSinceCaptureStart = i.nowMs - (firstReadAtMs ?: i.nowMs),
                modeInCommunication = i.mode == ModeKind.IN_COMMUNICATION, voiceCommPlayerExists = i.voiceCommPlayerExists, inCallSeenFirst = i.inCallSeenFirst,
                appCallHeld = i.appCallHeld, appCallSettingOn = voipSettingOn(), daemonConnected = i.engineCanSwitch,
                voiceCallHasNoSideFor1500ms = i.vcFarRunMs >= SwitchThresholds.SHIPPED_MIC_NO_SIDE_MS && lastNearRunMs >= SwitchThresholds.SHIPPED_MIC_NO_SIDE_MS,
            ),
        )
        line(CallSwitchLog.micClearance(clearance))
        // K3 is refused by the recorder until a build is cleared (REFUSED_NOT_CLEARED); the path says so, with the reason the call was declared for.
        line(CallSwitchLog.micPath(CallSwitchLog.MicPath.REFUSED_NOT_CLEARED, why))
    }

    override fun logProbe(result: ProbeState, why: RouteReason?, count: Int) { line(CallSwitchLog.probeResult(result, why, count)) }
    override fun logSwitchDone(to: FarChoice, gapMs: Long) {
        // K1: the recorder refuses an unproven release, so a switch that is OK was PROVEN; its both-sides gate is the relay's and says its result in its own line. A K2 needs no proof and has no gate.
        val proof = if (lastSwitchWasK1) CallSwitchLog.ProofLabel.PROVEN else CallSwitchLog.ProofLabel.NOT_NEEDED
        val gate = if (lastSwitchWasK1 && to == FarChoice.SINK) CallSwitchLog.GateLabel.PENDING else CallSwitchLog.GateLabel.NOT_RUN
        line(CallSwitchLog.switchDone(to, if (gapMs > 0L) gapMs else lastSwitchGapMs, proof, gate))
    }
    override fun logSwitchRefused(to: FarChoice, result: SwitchResult, threw: Throwable?) {
        line(if (threw != null) CallSwitchLog.switchThrew(to, threw) else CallSwitchLog.switchRefused(to, result, switchStep, switchCode))
    }
    override fun logSummary(summary: CallSummary) { line(CallSwitchLog.summary(summary)) }
    override fun logLines(lines: List<SafeLine>) { lines.forEach(::line) }
    override fun logSpans(spans: List<SourceSpan>, verdict: SegmentVerdict) {
        spans.forEach { line(CallSwitchLog.sourceSpan(it)) }
        line(CallSwitchLog.verdict(verdict))
    }
    override fun publishSources(spans: List<SourceSpan>) { publishSpans(spans) }

    /** The last both-sides gate result a takeover told (the first check or the far-only one after a swap). Null until one comes; written on the relay thread, read on `cv-route`. */
    @Volatile private var gate: CallSwitchLog.GateLabel? = null

    /** A gate verdict from the takeover's relay. A Pending one says nothing yet. */
    fun noteGate(verdict: com.baba.callvault.services.recording.handoff.GateVerdict) {
        gate = when (verdict) {
            is com.baba.callvault.services.recording.handoff.GateVerdict.Pass -> CallSwitchLog.GateLabel.PASS
            is com.baba.callvault.services.recording.handoff.GateVerdict.Fail -> CallSwitchLog.GateLabel.FAIL
            com.baba.callvault.services.recording.handoff.GateVerdict.Pending -> return
        }
    }

    override fun gateLabel(): CallSwitchLog.GateLabel = gate ?: CallSwitchLog.GateLabel.NOT_RUN

    /** The call's first line (V-1, V-6): the gate flag, the recorder level and the voice network class. Told by the first read, on `cv-route`. */
    private fun logStart() {
        val level = RecorderConnection.service?.let { runCatching { it.recorderApiLevel() }.getOrNull() }
        val net = when (WifiCallRoute.voiceNetworkClass(app)) { "IWLAN" -> CallSwitchLog.VoiceNet.IWLAN; "UNKNOWN" -> CallSwitchLog.VoiceNet.UNKNOWN; else -> CallSwitchLog.VoiceNet.MOBILE }
        line(CallSwitchLog.callStart(CallSwitchEnable.isOn(), level, net))
    }

    override fun logStay(decision: RouteDecision) { line(CallSwitchLog.stay(decision)) }
    override fun logSwitched(to: FarChoice, decision: RouteDecision, used: Int) { line(CallSwitchLog.switched(to, decision, used)) }

    private companion object {
        const val FLAG_CHECK = 1; const val FLAG_PROBE = 2; const val FLAG_CANDIDATE_OPEN = 8; const val FLAG_CANDIDATE_CLOSE = 16
        const val K1_POLL_MS = 250L
    }
}
