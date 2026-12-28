/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.DecisionLines
import com.baba.callvault.utils.safelog.templates.VoipLines
import com.baba.callvault.system.storage.CutOffRescueWorker
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.Executor

/**
 * Notices VoIP calls starting and ending.
 *
 * There is no `PHONE_STATE` broadcast for WhatsApp/Signal/Telegram, so the signal used here is the
 * **audio mode**: a VoIP app puts the device into `MODE_IN_COMMUNICATION` for the duration of a call.
 * Carrier calls use `MODE_IN_CALL` instead, so the two paths cannot collide.
 *
 * The mode is deliberately the only thing inspected. An earlier version keyed off the
 * `USAGE_VOICE_COMMUNICATION` usage on [AudioPlaybackConfiguration]s, which does not work from an
 * ordinary app: the framework hands out **anonymised** playback configurations to callers without
 * `MODIFY_AUDIO_ROUTING` (only the shell-uid daemon holds that), so the real usage is never visible and
 * detection silently never fired. `AudioManager.getMode()` needs no permission and is not redacted.
 *
 * Detection is free to run late. The capture policy is armed when the feature is switched on (see
 * [VoipCaptureController]) and only the POLICY must predate the call — the sink can be created on a
 * call already in progress.
 *
 * Hosted by [DaemonKeepAliveService], already a permanent foreground service, so this costs no extra
 * process and no second notification, and VoIP gets the same lifetime as carrier recording.
 */
class VoipCallDetector(private val context: Context) {

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executor { handler.post(it) }
    private var registered = false

    // A continuous judge may span several calls. Only matching tracks AND owner can spend a tap.
    private data class HeldTap(val tracks: String, val owner: String?)
    private var heldTap: HeldTap? = null
    private var observedOwner: String? = null

    /** A Record tap known before detection started ([onRecordTap]); consumed by the start that answers it. Main thread only. */
    private var coldTap = false
    private val heldTapDeadline = Runnable { resolveHeldTap(atDeadline = true) }

    /** True while we believe a VoIP call is up, so repeat signals don't restart the recording. */
    private var callActive = false

    /**
     * True while the app call is held open across a carrier call.
     *
     * The app call has NOT ended — it is on hold in its own app — so [callActive] deliberately stays
     * true. Clearing it would let the mode event that arrives when the phone call finishes look like
     * a brand new app call, which is precisely the behaviour that produced two files for one
     * conversation.
     */
    private var suspendedForCarrier = false

    // ---- BabApps item 107: the ring-time mode dip of an outgoing Telegram / AyuGram call ----
    /** When the current app call was detected (elapsedRealtime), for [VoipRingDipPolicy]. */
    private var callDetectedAt = 0L

    /** True once this detector has seen a non-call audio mode, so a call it then detects began while it watched. */
    private var sawNoCallSinceRegister = false

    /** True once a call-voice player (vcPlay>0) was seen in the current call. */
    private var voicePlayerSeen = false

    /** True while the pending end was scheduled as a ring-time dip (long wait). */
    private var endDeferredAsRingDip = false

    // ---- BabApps item 108: an app call that never leaves MODE_NORMAL (LINE), see [VoipNormalModePolicy] ----
    /** True while the current call was started from its audio, not from the mode. */
    private var normalModeCall = false

    /**
     * The current call was started from its call-voice pair (item 108), kept when the mode takes it over, so a
     * return to NORMAL with the pair still live hands it back to the pair watch (review C14).
     */
    private var startedNormal = false

    /** When the current normal-mode call was started (elapsedRealtime), for the stop line. */
    private var normalModeStartedAt = 0L

    /** Since when a call-voice player AND a call-voice recording have both been live in NORMAL mode; 0 = not. */
    private var normalCandidateSince = 0L

    /** Recorder binders whose live audio lists could not be read: later judges on such a binder go straight to the dump (BabApps #579). */
    private val liveUnread = VoipJudgeLookup.LiveUnreadMemory()

    /** The candidate's check already logged a failed audio read (merge gate: logged once, re-armed every time). */
    private var confirmReadFailureLogged = false

    /** The last "voice audio in normal mode" counts that were written to the DEBUG log, so a line is written once per change (BabApps #325). */
    private var lastNormalVoiceKey: String? = null

    internal val ownersReadRunning get() = judge.busySlots.isNotEmpty()
    internal val currentReadRunning get() = judge.currentReadRunning

    /**
     * Set while the mode is in the IN_COMMUNICATION stretch of a carrier call (a Samsung Wi-Fi call).
     * See [VoipStrayStartPolicy]: without it the hang-up left a stray 1 s `_voip` file (#45).
     */
    private var carrierEpisode = VoipStrayStartPolicy.Latch()
    private val strayNote = StrayStartNote()

    /** Looks again when a carrier-episode tail ends, in case an app call carried on through it. */
    private val tailRecheck = Runnable { evaluate(audioManager?.mode ?: AudioManager.MODE_NORMAL) }

    // ---- G03-A (BabApps #255, #433, #450): the start is decided off the main thread, per call episode ----
    /** The start's own thread: identity reads, the skip confirmation, "Ask me", the start itself (VoipStartWorker). */
    private val startWorker = VoipStartWorker()

    /** The live episode's identity reads, for a Record tap (M6). */
    private val identityCache = CallIdentityCache({ android.os.SystemClock.elapsedRealtime() })

    /** Counts call episodes (main thread). Per-call state is keyed by it, never by a timestamp. */
    private var episodeCounter = 0

    /** The live episode's id, 0 when none: written on main, read by the worker before it acts. */
    @Volatile private var liveEpisode = 0

    /** The live episode's start run (main thread only). */
    private var micStart: VoipMicStart? = null
    private fun newMicStart() = VoipMicStart(
        startWorker.fenced()::post, endSeen, { context.noBackupFilesDir },
    ) { CallEndLog.record(context, it) }
    private var startRun: VoipStartRun? = null

    /** The live episode was "Ask me" (its extra start after TOO_LATE is then the Record tap's). */
    private var liveEpisodeAsk = false

    /** §5.1: one more start per episode after a TOO_LATE refusal, on a new call-voice player (main thread only). */
    private val extraStart = ExtraStartGate()


    /** Set while a recording is running, so the host can reflect it in its notification. */
    @Volatile
    var isRecording: Boolean = false
        private set

    /** Notified when [isRecording] changes, so the keep-alive notification can show the state. */
    var onRecordingStateChanged: (() -> Unit)? = null

    init {
        // A start that first settled a leftover recorder session off the main thread finishes later (C2).
        VoipRecordingCoordinator.onDeferredStartFinished = {
            isRecording = VoipRecordingCoordinator.isRecording
            onRecordingStateChanged?.invoke()
        }
    }

    /**
     * The mode listener, Android 12+ only. Never a field initializer: Android 11 has no listener type, and building one
     * there threw from this constructor and crash-looped the keep-alive (see [ModeChangeSubscription]).
     */
    private var modeSubscription: ModeChangeSubscription? = null

    private fun onModeChanged(mode: Int) {
        if (mode != AudioManager.MODE_NORMAL && normalCandidateSince != 0L) clearNormalCandidate()
        evaluate(mode)
        if (mode == AudioManager.MODE_NORMAL) watchNormalMode()
        probe("mode")
    }

    // ---- #53 diagnostic: logs only, decides nothing (see [VoipEndProbe]) ----
    private var lastProbe: VoipEndProbe.Snapshot? = null
    private var probeTailUntil = 0L
    private var heartbeatScheduled = false

    /** Logs the end-of-call signals when they change, while a call is up and for a while after. */
    private fun probe(reason: String, always: Boolean = false) {
        val am = audioManager ?: return
        if (!callActive && !carrierEpisode.active && android.os.SystemClock.elapsedRealtime() > probeTailUntil) return
        val now = runCatching { VoipEndProbe.capture(am) }.getOrNull() ?: return
        if (callActive && now.voiceCallPlayers > 0) voicePlayerSeen = true
        if (always || VoipEndProbe.isWorthLogging(lastProbe, now)) {
            AppLogger.i(TAG, "endprobe[$reason] callActive=$callActive ${VoipEndProbe.describe(now)}")
        }
        lastProbe = now
        if (!heartbeatScheduled) {
            heartbeatScheduled = true
            handler.postDelayed(probeHeartbeat, PROBE_HEARTBEAT_MS)
        }
    }

    /** Shows the mode still being held (or not) when nothing changes — the Honor symptom. */
    private val probeHeartbeat: Runnable = Runnable {
        heartbeatScheduled = false; runCatching { VoipNotReadyMiss.heartbeat?.invoke() } // BabApps #554 C1
        probe("tick", always = true)
        // A carrier call that ends with no audio event would otherwise leave the latch up.
        if (carrierEpisode.active) evaluate(audioManager?.mode ?: AudioManager.MODE_NORMAL)
        // A normal-mode call has no mode event to end it: the heartbeat is its backstop (item 108).
        if (normalModeCall) watchNormalMode()
        micStart?.onChange()
    }

    /**
     * Secondary trigger for API 30, where [AudioManager.OnModeChangedListener] does not exist. The
     * configurations themselves are ignored (they are anonymised for us) — this only says "something
     * about playback changed, go re-read the mode".
     */
    private val playbackTrigger = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            startRun?.onAudioChange()
            maybeExtraStart()
            runCatching { audioManager?.mode }.onFailure(::reportSnapshotFailure).getOrNull()?.let { evaluate(it) }
            probe("playback")
            watchNormalMode()
            micStart?.onChange()
        }
    }

    /** The recording side of the same watch: a call-voice recording opening or closing (item 108). */
    private val recordingTrigger = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            startRun?.onAudioChange()
            watchNormalMode()
            micStart?.onChange()
        }
    }

    /**
     * The first sign the call is ending, before the debounce (C32): the recorder dying at the screen change that
     * comes with a hang-up is not a death DURING the call. Cleared whenever the call goes on.
     */
    private val endSeen = VoipDaemonContinuity.EndSeenStamp { android.os.SystemClock.elapsedRealtime() }

    /** A call's mode can wobble briefly on route changes, so ending is debounced. */
    private val endCallRunnable = Runnable {
        if (callActive) {
            endEpisode()
            callActive = false
            VoipArmState.onCallOver()
            com.baba.callvault.integrations.adb.DuringCallsWd.onCallIdle()
            com.baba.callvault.integrations.adb.RecorderRingPing.onCallIdle()
            suspendedForCarrier = false
            handler.removeCallbacks(suspendTimeout)
            AppLogger.i(TAG, "VoIP call ended")
            if (normalModeCall) logNormalModeStopped()
            normalModeCall = false
            startedNormal = false
            handler.removeCallbacks(normalEndRunnable)
            probeTailUntil = android.os.SystemClock.elapsedRealtime() + PROBE_TAIL_MS
            probe("ended", always = true)
            // Take the prompt down with the call. Leaving it would offer to record a call that is
            // over, and tapping it would start a recording of nothing.
            VoipRecordPrompt.cancel(context)
            val neverConnected = VoipRingDipPolicy.neverConnected(endDeferredAsRingDip, voicePlayerSeen)
            endDeferredAsRingDip = false
            val endSeenAtMs = endSeen.take()
            runCatching { VoipRecordingCoordinator.onCallEnded(context, neverConnected, endSeenAtMs) }
                .onFailure { AppLogger.w(TAG, "VoIP stop failed: ${it.message}") }
            CutOffRescueWorker.schedule(context)
            // The app call is over: a recording no process owns (left by a CallVault that was killed during this
            // call) is stopped now rather than at the rescue check, and a call-free moment is noted only if no
            // phone call is up either (C2).
            OrphanRecorderSession.settleAsync(context, SettleTrigger.APP_CALL_ENDED)
            isRecording = false
            onRecordingStateChanged?.invoke()
        }
    }

    /**
     * The debounced end: [endCallRunnable] only if the mode still says the call is over.
     *
     * Scheduled on a mode change, carried out 1.5 s later. The mode is read again at that point,
     * because a mode that dipped and came back is a call still in progress.
     */
    private val debouncedEndRunnable = Runnable {
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        if (!VoipSwitchPolicy.stillEnded(mode, callActive, suspendedForCarrier)) {
            AppLogger.i(TAG, "The audio mode came back (mode=$mode) — the app call is still up, recording continues")
            endSeen.clear()
            return@Runnable
        }
        if (handBackToPairWatchIfLive()) return@Runnable
        endCallRunnable.run()
    }

    /**
     * A call started from its call-voice pair, back in NORMAL with the pair still live, goes back to the pair watch
     * instead of ending (review C14). Returns true when it did.
     */
    private fun handBackToPairWatchIfLive(): Boolean {
        if (!startedNormal || !callActive) return false
        val snap = audioManager?.let { am -> runCatching { VoipEndProbe.capture(am) }.getOrNull() } ?: return false
        if (!VoipNormalModePolicy.handBackToPairWatch(startedNormal, snap.mode, snap.voiceCallPlayers, snap.voiceCommRecorders)) return false
        handler.removeCallbacks(debouncedEndRunnable)
        endSeen.clear()
        endDeferredAsRingDip = false
        normalModeCall = true
        CallEndLog.record(context, SafeLine.of(VoipLines.DET_LEFT_CALL_MODE_STILL_LIVE))
        return true
    }

    /**
     * Last resort. A held recording keeps an encoder, a muxer and the output fd open the whole time,
     * so a signal that never arrives would leak all three and lose the recording outright. If the
     * phone call somehow never reports finishing, finalise what we have.
     *
     * Declared after [endCallRunnable] because it calls it: the other order is a forward reference
     * that Kotlin rejects outright.
     */
    private val suspendTimeout: Runnable = Runnable {
        if (suspendedForCarrier) {
            AppLogger.w(TAG, "App call held for a carrier call for too long — finalising what we have")
            endCallRunnable.run()
        }
    }

    /**
     * Starts recording a call already under way — the answer to the "Ask me" prompt.
     *
     * Ignored unless a call is actually up: the prompt is dismissable and the action could arrive
     * late, and starting a capture with no call would produce a file of silence.
     */
    /**
     * The prompt's Record tap, possibly the very event that started this process (sweep H2, r2b N4): detection starts with the
     * tap already known, so a call found by that start takes the tap as its answer (no second prompt), and the tap is then
     * acted on, held or told like any other. Main thread.
     */
    fun onRecordTap() {
        coldTap = true
        try {
            sync()
        } finally {
            if (coldTap) {
                coldTap = false
                startNow()
            }
        }
    }

    fun startNow() {
        val decision = VoipManualStartPolicy.decide(
            callActive, isRecording, normalModeCall, carrierCallUp = !VoipTelephonyGate.mayStartNow(context),
        )
        if (decision == VoipManualStartPolicy.Decision.RefuseCarrierCall) {
            CallEndLog.record(context, SafeLine.of(VoipLines.DET_TAP_DURING_PHONE_CALL))
            VoipRecordPrompt.cancel(context)
            return
        }
        if (decision !is VoipManualStartPolicy.Decision.Start) {
            AppLogger.i(TAG, "Manual app-call start ignored (callActive=$callActive recording=$isRecording)")
            if (!registered) {
                // Not watching (detection off, or its start failed): "no call" here is unknown, not proven. The tap is told
                // always-on and the prompt stays, so the user can tap again once detection runs (sweep H2).
                CallEndLog.record(context, SafeLine.of(VoipLines.DET_TAP_DETECTION_NOT_RUNNING))
                return
            }
            if (isRecording) {
                VoipRecordPrompt.cancel(context)
                return
            }
            // Watching, but the first look at a normal-mode call (HOLD_MS, then the owners judge) has not ended: "no call" is
            // not known yet. Hold the tap until it ends (sweep H2, G07-B r2 H1).
            if (normalCandidateSince != 0L && !judge.candidate.final) {
                holdTap()
                return
            }
            CallEndLog.record(context, SafeLine.of(VoipLines.DET_TAP_NO_CALL_FOUND))
            VoipRecordPrompt.cancel(context)
            return
        }
        AppLogger.i(TAG, "Recording this app call on the user's request (normal-mode=${decision.viaNormalMode})")
        VoipRecordPrompt.cancel(context)
        // The call's own kind (review C26): a LINE call recognised in MODE_NORMAL (item 108) starts as one. Off the main
        // thread (#255): the label comes from the episode's cached CONFIRMED read, else one fresh read; a Record tap records
        // either way, whatever the per-app list says (N2-008).
        recordTap(decision.viaNormalMode)
    }

    private fun recordTap(viaNormalMode: Boolean) {
        val ep = liveEpisode
        val posted = VoipStartHost.recordTap(
            context, startWorker, identityCache, host(),
            episode = ep, viaNormalMode = viaNormalMode, callDetectedAt = callDetectedAt,
        )
        if (!posted) CallEndLog.record(context, SafeLine.of(VoipLines.DET_TAP_WORKER_NOT_RUNNING, Arg.seq(ep)))
    }

    private fun observeTracks(sig: VoipJudgeSignal.Sig) {
        if (sig.value != VoipJudgeHistory.state.sig.value) observedOwner = null
        if (sig.pullWorthy && heldTap?.tracks?.let { it != sig.value } == true) dropHeldTap(TapDrop.NEW_CALL)
        judge.observe(sig)
    }

    private fun checkTapOwner(a: VoipJudgeLookup.Answer) {
        if (a.owners == null) return // A silent host does not identify another call.
        val owner = a.players.singleOrNull()?.takeIf { a.complete && it == a.recorders.singleOrNull() }
        observedOwner = owner
        val tap = heldTap ?: return
        if (owner == null || tap.owner != null && tap.owner != owner) dropHeldTap(TapDrop.NEW_CALL)
        else heldTap = tap.copy(owner = owner)
    }

    private fun promptStillPresent(): Boolean = runCatching {
        context.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any {
            it.id == VoipRecordPrompt.NOTIFICATION_ID
        }
    }.onFailure { AppLogger.w(TAG, "Cannot check held prompt: ${it.javaClass.simpleName}") }.getOrDefault(false)

    private fun holdTap() {
        if (heldTap != null) return
        val sig = VoipJudgeHistory.state.sig
        heldTap = HeldTap(sig.value, observedOwner)
        if (sig.players != 1 || sig.recordings != 1 || sig.unparsed != 0) {
            dropHeldTap(TapDrop.NEW_CALL)
            return
        }
        handler.postDelayed(heldTapDeadline, TAP_HOLD_MAX_MS)
        CallEndLog.record(context, SafeLine.of(VoipLines.DET_TAP_HELD))
    }

    /**
     * The first check of the candidate ended (a start, a final no, the pair gone, the fast tries spent) or its deadline passed:
     * act on a held tap. A call that is up records; a check that found no app call withdraws the prompt; a check still without
     * an answer keeps the prompt (unknown is not "no call"). Each outcome writes one always-on line. Main thread.
     */
    private fun resolveHeldTap(atDeadline: Boolean) {
        val tap = heldTap ?: return
        heldTap = null
        handler.removeCallbacks(heldTapDeadline)
        if (callActive) {
            startNow()
            return
        }
        if (atDeadline && normalCandidateSince != 0L) {
            // Unknown is not "no call": the tap stays the user's answer for this call, and the prompt stays too (r2b N2).
            heldTap = tap
            CallEndLog.record(context, SafeLine.of(VoipLines.DET_TAP_NO_ANSWER_BY_DEADLINE))
            return
        }
        CallEndLog.record(context, SafeLine.of(VoipLines.DET_TAP_NO_CALL_AFTER_CHECK))
        VoipRecordPrompt.cancel(context)
    }

    /**
     * A held tap whose candidate is gone (the pair ended, the mode left NORMAL, the call ended) or whose call another start
     * claimed: dropped with the always-on no-call line, and the prompt for that call withdrawn. Never kept for a later call.
     */
    private fun dropHeldTap(why: TapDrop) {
        if (heldTap == null) return
        heldTap = null
        handler.removeCallbacks(heldTapDeadline)
        // Says WHY (G07-B r2d): a call was found and went away, or something else claimed it; "no app call found" is only the
        // judge's own final no ([resolveHeldTap]).
        CallEndLog.record(context, SafeLine.of(VoipLines.DET_TAP_DROPPED, Arg.line(SafeLine.of(why.template))))
        VoipRecordPrompt.cancel(context)
    }

    /** The edges the start run needs, bound to this detector. */
    private fun host(): VoipStartHost = VoipStartHost(
        context, { liveEpisode }, handler, micStart,
        refresh = {
            isRecording = VoipRecordingCoordinator.isRecording
            onRecordingStateChanged?.invoke()
        },
        tooLate = { ep -> if (ep == liveEpisode) extraStart.onTooLate(ep, vcPlayersNow()) },
    )

    private fun vcPlayersNow(): Int = audioManager?.let { am -> runCatching { VoipEndProbe.capture(am) }.getOrNull()?.voiceCallPlayers } ?: 0

    /** §5.1: a new call-voice player after a TOO_LATE refusal gets ONE more start (ExtraStartGate caps it per episode). */
    private fun maybeExtraStart() {
        if (!callActive || liveEpisode == 0 || VoipRecordingCoordinator.isRecording) return
        if (!extraStart.onPlayback(liveEpisode, vcPlayersNow())) return
        CallEndLog.record(context, SafeLine.of(VoipLines.DET_NEW_PLAYER_AFTER_TOO_LATE, Arg.seq(liveEpisode)))
        if (liveEpisodeAsk) recordTap(normalModeCall)
        else beginEpisode(ask = false, viaNormalMode = normalModeCall, trigger = VoipStartEffects.TRIGGER_NEW_PLAYER)
    }

    /**
     * A call episode begins (or, for [trigger] "recorder reconnect", is started again): its start is read and decided on the
     * worker. Nothing here reads the recorder, the caller or the contacts (#255).
     */
    private fun beginEpisode(ask: Boolean, viaNormalMode: Boolean, trigger: String) {
        startRun?.end()
        val ep = if (trigger == VoipStartEffects.TRIGGER_START) ++episodeCounter else liveEpisode
        liveEpisode = ep
        if (trigger == VoipStartEffects.TRIGGER_START) micStart = newMicStart()
        if (trigger == VoipStartEffects.TRIGGER_START) liveEpisodeAsk = ask
        val fx = VoipStartEffects(
            context,
            VoipStartEffects.CallInfo(ask, viaNormalMode, callDetectedAt, VoipRecordingCoordinator.callEndCount, trigger),
            identityCache, host(),
        )
        val run = VoipStartRun(ep, startWorker.fenced(), fx) { android.os.SystemClock.elapsedRealtime() }
        startRun = run
        if (!run.begin()) CallEndLog.record(context, SafeLine.of(VoipLines.DET_WORKER_NOT_RUNNING, Arg.seq(ep)))
    }

    /** An "Ask me" episode whose answer is a held Record tap: the episode exists for the tap, with no prompt run. Main thread. */
    private fun openEpisodeForHeldTap() {
        startRun?.end()
        startRun = null
        micStart = newMicStart()
        liveEpisode = ++episodeCounter
        liveEpisodeAsk = true
        CallEndLog.record(context, SafeLine.of(VoipLines.DET_HELD_TAP_ANSWERS_PROMPT, Arg.seq(liveEpisode)))
    }

    /** The live episode is over: its start run stops, its cache and any wait for the recorder go. Main thread. */
    private fun endEpisode() {
        dropHeldTap(TapDrop.CALL_ENDED) // a call ending takes any tap with it
        startRun?.end()
        startRun = null
        extraStart.clear()
        val ep = liveEpisode
        liveEpisode = 0
        micStart?.end()
        micStart = null
        if (ep != 0) {
            identityCache.drop(ep)
            VoipStartRecovery.clear(ep)
        }
    }

    /** The recorder connected while a call it missed is still up (§2.5, M6): start it once, as an ordinary start. */
    private fun onRecorderBack(w: VoipStartRecovery.Waiting) {
        if (!callActive || liveEpisode != w.episode || VoipRecordingCoordinator.isRecording) return
        CallEndLog.record(context, SafeLine.of(VoipLines.DET_RECORDER_CONNECTED, Arg.seq(w.episode)))
        if (w.manual) recordTap(normalModeCall) else beginEpisode(ask = false, viaNormalMode = normalModeCall, trigger = VoipStartEffects.TRIGGER_RECONNECT)
    }

    /**
     * Ends an app-call recording because a carrier call has been answered, so the carrier call is recorded.
     *
     * The mode listener cannot be relied on for this: on a ROM where an IMS carrier call reads as
     * MODE_IN_COMMUNICATION, the mode never changes when the phone call starts, so nothing would fire
     * and the capture would run on through it. The telephony broadcast is the signal that does arrive.
     */
    fun abortForCarrierCall(): Boolean {
        if (!callActive) return false   // no app call held: nothing ended here (the caller says so, review L3)
        handler.removeCallbacks(debouncedEndRunnable)
        endDeferredAsRingDip = false

        // End it, never hold it (review C1, interim). Holding kept the app-call recording "active" through the
        // phone call, so the carrier recorder stood down and the recorder refused a second session: the phone
        // call was never recorded. Until the recorder can run a carrier session beside a parked app call, the
        // app call ends here and is published; returning to it after the phone call starts a new file. Two
        // files for one app conversation is the known cost; a phone call nobody records is the loss this stops.
        AppLogger.i(TAG, "A carrier call was answered — ending the app-call recording so the phone call can be recorded")
        if (normalModeCall) logNormalModeStopped()
        normalModeCall = false
        startedNormal = false
        handler.removeCallbacks(normalEndRunnable)
        endEpisode()
        callActive = false
        VoipArmState.onCallOver()
        com.baba.callvault.integrations.adb.DuringCallsWd.onCallIdle()
        com.baba.callvault.integrations.adb.RecorderRingPing.onCallIdle()
        suspendedForCarrier = false
        VoipRecordPrompt.cancel(context)
        // Off the main thread (the stop can take seconds); the phone call's start waits for it, bounded (C1).
        // The carrier answer is this call's real end: its stamp is the earlier END mark if one is up, else now.
        VoipRecordingCoordinator.endInBackground(context, endSeen.take() ?: android.os.SystemClock.elapsedRealtime())
        isRecording = false
        onRecordingStateChanged?.invoke()
        return true
    }

    /**
     * Reacts to an audio-mode change.
     *
     * The decision itself lives in [VoipSwitchPolicy] so it can be tested — it has four states and
     * three modes, and none of it is reachable through a real [AudioManager]. This method only
     * carries the decision out.
     */
    private fun evaluate(mode: Int) {
        if (!com.baba.callvault.services.recording.aftercall.AfterCallPolicy.isCallAudioMode(mode)) sawNoCallSinceRegister = true
        val latched = VoipStrayStartPolicy.afterMode(carrierEpisode, mode)
        if (carrierEpisode.active && !latched.active) {
            AppLogger.i(TAG, "Carrier episode over (mode=${VoipEndProbe.modeName(mode)}); app-call starts allowed again")
            probeTailUntil = android.os.SystemClock.elapsedRealtime() + PROBE_TAIL_MS
        }
        carrierEpisode = latched
        if (normalModeCall) {
            if (mode == AudioManager.MODE_IN_COMMUNICATION) {
                // The app moved into call mode after all: from here the mode-driven rules own this call.
                normalModeCall = false
                handler.removeCallbacks(normalEndRunnable)
                endSeen.clear()
                AppLogger.i(TAG, "The normal-mode app call entered call mode — the mode now drives it")
            } else if (callActive) {
                return   // watchNormalMode() drives the end of this call
            }
        }
        when (VoipSwitchPolicy.decide(mode, callActive, suspendedForCarrier)) {
            VoipSwitchPolicy.Action.NOTHING -> return

            // A phone call is still up and an app call is held behind it. Waiting is the whole point.
            VoipSwitchPolicy.Action.HOLD -> return

            VoipSwitchPolicy.Action.RESUME -> {
                handler.removeCallbacks(suspendTimeout)
                handler.removeCallbacks(debouncedEndRunnable)
                endSeen.clear()
                suspendedForCarrier = false
                runCatching { VoipRecordingCoordinator.setSuspendedForCarrierCall(context, false) }
                    .onFailure { AppLogger.w(TAG, "VoIP resume failed: ${it.message}") }
                isRecording = VoipRecordingCoordinator.isRecording
                onRecordingStateChanged?.invoke()
                return
            }

            VoipSwitchPolicy.Action.END -> {
                handler.removeCallbacks(debouncedEndRunnable)
                if (handBackToPairWatchIfLive()) return
                // Read the players now: the probe that follows this event runs after it.
                runCatching { audioManager?.let { VoipEndProbe.capture(it) } }.getOrNull()
                    ?.takeIf { it.voiceCallPlayers > 0 }?.let { voicePlayerSeen = true }
                val age = android.os.SystemClock.elapsedRealtime() - callDetectedAt
                val delayMs = VoipRingDipPolicy.endDelayMs(age, voicePlayerSeen)
                endDeferredAsRingDip = VoipRingDipPolicy.isRingDip(age, voicePlayerSeen)
                if (endDeferredAsRingDip) {
                    AppLogger.i(TAG, "Audio mode left call mode ${age}ms into the call with no call-voice player seen — " +
                        "keeping the session up to ${delayMs / 1000}s in case it is the ring and the call mode returns")
                }
                endSeen.mark()
                handler.postDelayed(debouncedEndRunnable, delayMs)
                return
            }

            // The mode dipped and came back inside the debounce: the call never ended.
            VoipSwitchPolicy.Action.STAY -> {
                endDeferredAsRingDip = false
                endSeen.clear()
                if (handler.hasCallbacks(debouncedEndRunnable)) {
                    handler.removeCallbacks(debouncedEndRunnable)
                    AppLogger.i(TAG, "Audio mode dipped and came back — the app call continues")
                }
                return
            }

            VoipSwitchPolicy.Action.START -> {
                val live = audioManager?.mode ?: mode
                if (!VoipSwitchPolicy.stillStarting(live, callActive, suspendedForCarrier)) {
                    AppLogger.i(TAG, "mode=IN_COMMUNICATION was reported, but the mode is already $live — the app call is over, not recording")
                    return
                }
            }
        }
        startAppCall(viaNormalMode = false)
    }

    /**
     * Carries out a start: the carrier-call checks, then the recording (or the "Ask me" prompt).
     *
     * The body of what used to be inline in [evaluate]; [viaNormalMode] is the only difference (item 108):
     * the call was recognised from its audio, the mode is NORMAL, and the log says so.
     */
    /**
     * [tapAnswers]: this start is the one a held Record tap was given for (the judge of the tap's own normal-mode candidate).
     * A held tap belongs to that candidate only: any other start is another call and must ask again (G07-B r2c).
     */
    private fun startAppCall(viaNormalMode: Boolean, tapAnswers: Boolean = false) {
        if (!tapAnswers) dropHeldTap(TapDrop.NEW_CALL)
        try {
            startAppCallBody(viaNormalMode, answeredByTap = tapAnswers || coldTap)
        } finally {
            when {
                callActive && coldTap -> {
                    coldTap = false
                    startNow()
                }
                callActive && tapAnswers -> resolveHeldTap(atDeadline = false)
                // Its own start was refused (a carrier call, the master switch): there is no app call for the tap.
                tapAnswers -> dropHeldTap(TapDrop.PHONE_CALL)
            }
        }
    }

    private fun startAppCallBody(viaNormalMode: Boolean, answeredByTap: Boolean) {
        run {
            // The mode alone does not prove this is an app call. A carrier call carried over IMS
            // (Wi-Fi calling, some VoLTE stacks) can present as MODE_IN_COMMUNICATION too, and acting
            // on it would record a phone call the carrier path is already recording — see
            // [VoipTelephonyGate]. Deliberately NOT marking callActive: we believe no app call is up,
            // so a later mode event is free to reconsider once the phone call is over.
            val managed = !VoipTelephonyGate.mayStartNow(context)
            val now = android.os.SystemClock.elapsedRealtime()
            val inEpisode = carrierEpisode.active
            carrierEpisode = VoipStrayStartPolicy.afterTime(carrierEpisode, managed, now)
            val verdict = VoipStrayStartPolicy.verdict(latched = carrierEpisode.active, managedCall = managed)
            if (verdict != VoipStrayStartPolicy.Verdict.START) {
                carrierEpisode = VoipStrayStartPolicy.afterVerdict(carrierEpisode, verdict)
                VoipStrayStartPolicy.tailRemainingMs(carrierEpisode, now)?.let { wait ->
                    handler.removeCallbacks(tailRecheck)
                    handler.postDelayed(tailRecheck, wait + TAIL_RECHECK_SLACK_MS)
                }
                AppLogger.i(TAG, "${if (viaNormalMode) "normal-mode voice audio" else "mode=IN_COMMUNICATION"} but not an app call: $verdict (carrierEpisode=$carrierEpisode)")
                strayNote.refused(inEpisode, verdict, managed, viaNormalMode, now)?.let { CallEndLog.decision(context, it) }
                probe("refused")
                return
            }
            handler.removeCallbacks(debouncedEndRunnable)
            callActive = true
            endSeen.clear()   // the stamp belongs to one call: nothing a previous call left over
            callDetectedAt = android.os.SystemClock.elapsedRealtime()
            // G04-E (#124, design §7.2): an app call's first sign arms "only during calls" like a ring does (no effect in any other mode).
            com.baba.callvault.integrations.adb.DuringCallsWd.onCallSignal()
            com.baba.callvault.integrations.adb.RecorderRingPing.onCallSignal(context, ringing = false)
            // Its beginning, if this detector saw it begin (a non-call mode before it). A call already up when the
            // detector registered is one CallVault was restarted into (Q25): the killed process's value stays (C2).
            // A normal-mode call (item 108) has no mode edge to prove a beginning, so it notes none.
            if (sawNoCallSinceRegister && !viaNormalMode) OrphanRecorderSession.noteCallBegan(context)
            // A normal-mode call is recognised BY its call-voice player, so one has been seen.
            voicePlayerSeen = viaNormalMode
            endDeferredAsRingDip = false
            normalModeCall = viaNormalMode
            startedNormal = viaNormalMode
            normalModeStartedAt = callDetectedAt
            if (viaNormalMode) {
                CallEndLog.record(context, judge.carry(SafeLine.of(VoipLines.DET_NORMAL_MODE_DETECTED)))
            } else {
                AppLogger.i(TAG, "VoIP call detected (mode=IN_COMMUNICATION)")
            }

            // The master On/Off switch is off: the user turned recording off entirely, so a STOPPED
            // CallVault must be silent on app calls too — don't record and don't even offer to. (The
            // prompt's own Record action is gated as well, in VoipRecordingCoordinator.onCallStarted, but
            // the honest behaviour is to not raise a prompt that could not record anything.)
            if (!AppPreferences(context).getRecordingState().isRecordingAllowed) {
                AppLogger.i(TAG, "Master recording switch is off — not recording or offering this app call")
                // Always on (G12-A1, design §2.3): once per call, on the callActive edge; posted to cv-always-on from main.
                kotlin.run {
                    val line: SafeLine = VoipOutcome.safeLine(VoipOutcome.Reason.MASTER_SWITCH_OFF, null, null)
                    CallEndLog.decision(context, line)
                }
                VoipArmState.onExcludedByRule(callDetectedAt)   // #469: the receiver decided, by the user's own switch
                return
            }

            // "Ask me": arm, but let the user decide. The detector still runs — it has to, or there
            // would be nothing to prompt about — and only the automatic start is withheld.
            val prefs = AppPreferences(context)
            val action = RecordingPolicy.forVoipCall(
                voipEnabled = prefs.isVoipRecordingEnabled(),
                autoStart = prefs.isVoipAutoStartEnabled(),
            )
            if (action == RecordingPolicy.VoipAction.IGNORE) {
                // Always on (G12-A1, design §2.3): this refusal used to be a silent return.
                kotlin.run {
                    val line: SafeLine = VoipOutcome.safeLine(VoipOutcome.Reason.VOIP_SWITCHED_OFF, null, null)
                    CallEndLog.decision(context, line)
                }
                VoipArmState.onExcludedByRule(callDetectedAt)   // #469: the receiver decided, by the user's own setting
                return
            }
            // "Ask me" (N2-008) and the automatic start are both decided on the start worker: the identity read, the skip
            // confirmation (two agreeing reads, nothing captured in between), the ignored caller (#51), then the prompt or
            // the start. An ignored caller gets no prompt either: asking "record this?" about someone the user listed to
            // skip would make the list mean nothing.
            if (action == RecordingPolicy.VoipAction.OFFER && answeredByTap) {
                // The user already answered "Record" while this call was being checked: no second prompt, the tap records it.
                openEpisodeForHeldTap()
                return
            }
            if (action == RecordingPolicy.VoipAction.OFFER) {
                AppLogger.i(TAG, "App-call auto-start is off — offering to record instead")
                CallEndLog.decision(context, SafeLine.of(DecisionLines.VOIP_DECISION_OFFER))
            }
            // #469 (Q34): the proof the phone-call service waits for before it stands down. Set before the episode begins, on
            // this (main) thread, so a reader never sees a call this detector holds as "not taken".
            VoipArmState.onArmed(callDetectedAt)
            beginEpisode(ask = action == RecordingPolicy.VoipAction.OFFER, viaNormalMode = viaNormalMode, trigger = VoipStartEffects.TRIGGER_START)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // BabApps item 108: app calls that never leave MODE_NORMAL
    // ---------------------------------------------------------------------------------------------

    /**
     * Called on every playback or recording change (and on the heartbeat of a normal-mode call).
     *
     * Cheap and on the main thread: it only reads the counts the app is allowed to see. The owner of the
     * audio (its package) needs the recorder host, so that lookup runs off the main thread — see
     * [lookUpOwners].
     */
    private fun watchNormalMode() {
        val am = audioManager ?: return
        val snap = runCatching { VoipEndProbe.capture(am, strict = !normalModeCall) }
            .onFailure { if (!callActive) reportSnapshotFailure(it) }.getOrNull()
        if (snap == null) {
            if (!callActive) {
                dropHeldTap(TapDrop.NEW_CALL)
                judge.invalidateSnapshot()
                if (normalCandidateSince == 0L && coldFailures == 0) coldRetry()
            }
            return
        }
        if (coldFailures > 0) { coldFailures = 0; judgeClock.reset() }
        observeTracks(snap.vcSig)
        if (normalModeCall) {
            watchNormalModeCall(snap)
            return
        }
        val voiceAudio = snap.voiceCallPlayers > 0 || snap.voiceCommRecorders > 0
        if (snap.mode != AudioManager.MODE_NORMAL || !voiceAudio) {
            lastNormalVoiceKey = null
            clearNormalCandidate(
                dropWhy = when (snap.mode) {
                    AudioManager.MODE_NORMAL -> TapDrop.CALL_ENDED
                    AudioManager.MODE_IN_CALL, AudioManager.MODE_RINGTONE -> TapDrop.PHONE_CALL
                    else -> TapDrop.NEW_CALL
                },
            )
            // A mode change is the mode path's to judge (it resolves the tap when it starts); a pair gone in NORMAL is no call.
            if (snap.mode == AudioManager.MODE_NORMAL) resolveHeldTap(atDeadline = false)
            return
        }
        val both = snap.voiceCallPlayers > 0 && snap.voiceCommRecorders > 0
        // No owners lookup here (BabApps #325, C178): `dumpsys audio` in the recorder host runs only when a judge is due, that is
        // a candidate with BOTH a call-voice player and a call-voice recording that reached its confirm ([normalConfirmRunnable]).
        // One side live, a change of the player kinds or counts, or a change during a recorded call cost nothing; the judge writes
        // the owners line itself, with the verdict. What the app sees (the counts) goes to the DEBUG log once per change, with no
        // host call, so a one-sided or media-flipping stretch still leaves a trace.
        val key = "${snap.voiceCallPlayers}/${snap.voiceCommRecorders}"
        if (key != lastNormalVoiceKey) {
            lastNormalVoiceKey = key
            AppLogger.d(TAG, "normal-mode voice audio: ${VoipEndProbe.line(snap).render()} callActive=$callActive (no owners lookup; a judge looks when both sides reach the confirm)")
        }
        if (callActive || !both) {
            clearNormalCandidate()
            return
        }
        if (normalCandidateSince == 0L) {
            normalCandidateSince = android.os.SystemClock.elapsedRealtime()
            confirmReadFailureLogged = false
            judge.candidateFormed()
            normalCandidateSince = judge.candidate.formed
        }
    }

    /** The candidate is gone: a tap held for it goes too (no app call found), unless its own start takes it ([keepTap]). */
    private fun clearNormalCandidate(keepTap: Boolean = false, dropWhy: TapDrop = TapDrop.CALL_ENDED) {
        if (!keepTap) dropHeldTap(dropWhy)
        observedOwner = null
        judge.candidateEnded()
        normalCandidateSince = 0L
    }

    private fun reportSnapshotFailure(failure: Throwable) {
        if (confirmReadFailureLogged) return
        confirmReadFailureLogged = true
        CallEndLog.record(context, SafeLine.of(VoipLines.DET_CONFIRM_READ_FAILED, Arg.cls(failure)))
    }

    private var coldFailures = 0

    private fun coldRetry() {
        val delay = if (++coldFailures < VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES) VoipNormalModePolicy.JUDGE_RETRY_MS
        else minOf(VoipNormalModePolicy.JUDGE_SLOW_MAX_MS, VoipNormalModePolicy.JUDGE_SLOW_RETRY_MS shl
            (coldFailures - VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES).coerceAtMost(5))
        judgeClock.schedule(delay)
    }

    private val normalConfirmRunnable: Runnable = Runnable {
        val am = audioManager ?: return@Runnable
        val read = runCatching { VoipEndProbe.capture(am, strict = true) }
        val snap = read.getOrNull()
        if (snap == null) {
            dropHeldTap(TapDrop.NEW_CALL)
            // A transient read failure must not end the checks while the candidate lives (merge gate).
            val next = VoipNormalModePolicy.onConfirmReadFailed(
                candidateLive = (normalCandidateSince != 0L || coldFailures > 0) && !callActive,
                alreadyLogged = confirmReadFailureLogged,
            )
            if (next.log) {
                confirmReadFailureLogged = true
                val failedRead: SafeLine = SafeLine.of(
                    VoipLines.DET_CONFIRM_READ_FAILED,
                    read.exceptionOrNull()?.let { Arg.cls(it) } ?: Arg.line(SafeLine.of(CallLines.WORD_NULL)),
                )
                CallEndLog.record(context, failedRead)
            }
            if (next.rearm) {
                if (coldFailures > 0) coldRetry() else judge.localFailure()
            }
            return@Runnable
        }
        if (coldFailures > 0) {
            coldFailures = 0
            watchNormalMode()
            return@Runnable
        }
        observeTracks(snap.vcSig)
        val both = snap.mode == AudioManager.MODE_NORMAL && snap.voiceCallPlayers > 0 && snap.voiceCommRecorders > 0
        if (normalCandidateSince == 0L || callActive || !both) {
            if (!both) clearNormalCandidate()
            if (!both && snap.mode == AudioManager.MODE_NORMAL) resolveHeldTap(atDeadline = false)
            return@Runnable
        }
        lookUpOwners(snap)
    }

    private val judgeClock = VoipJudgeClock(handler, normalConfirmRunnable)
    private val judge: VoipJudgeDriver = VoipJudgeDriver(judgeClock, handler) { CallEndLog.record(context, it) }
    private val hostBackHook: () -> Unit = { handler.post { if (!callActive) judge.hostBackNow() } }
    private val marksListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppPreferences.Key.VOIP_USER_CALL_APPS.id) judge.marksChanged()
    }

    /** S3 is one main-thread turn. Only immutable launch inputs leave it. */
    private fun lookUpOwners(snap: VoipEndProbe.Snapshot) {
        val service = com.baba.callvault.server.RecorderConnection.service
        if (service == null) {
            judge.missing(SafeLine.of(VoipLines.DET_VOICE_AUDIO_HOST_NOT_CONNECTED, Arg.line(VoipEndProbe.line(snap)), Arg.flag(callActive)))
            return
        }
        judge.start(service) { plan -> launchLookup(snap, service, plan) }
    }

    private fun launchLookup(snap: VoipEndProbe.Snapshot, service: com.baba.callvault.server.IRecorderService, plan: VoipJudgeDriver.Plan) {
        val rememberedWhy = liveUnread.whyFor(service)
        val judgeMemo = judge.candidate.judgeMemo
        val noteUnproven = judgeMemo.mayNotePair()
        val faults = judgeMemo.liveFaultGate
        val callWasActive = callActive
        Thread {
            val answer = try {
                VoipJudgeLookup.lookup(context, service, rememberedWhy, snap.voiceCommRecorders > 0, callWasActive, noteUnproven,
                    trace = { line -> if (faults.admit()) handler.post { judge.sayDaily(line) } },
                    dumpAllowed = plan.allowed, slot = plan.tag.slot, options = plan.options)
            } catch (e: Exception) {
                AppLogger.w(TAG, "owners lookup failed: ${e.javaClass.simpleName}")
                val failed = VoipOwnersReader.Result(null, VoipOwnersReader.Source.Dump(VoipLiveOwners.Why.NOT_ANSWERED),
                    binderThrew = true, rememberUnread = false, dead = e is android.os.DeadObjectException)
                VoipJudgeLookup.Answer(failed, emptySet(), emptySet(), null)
            }
            handler.post {
                val pending = judge.complete(plan.tag, answer, service)
                if (pending != null && !callActive) lookedUp(pending, service)
            }
        }.apply { isDaemon = true; name = "cv-voip-owners" }.start()
    }

    private fun lookedUp(pending: VoipJudgeCandidate.Pending, service: com.baba.callvault.server.IRecorderService) {
        val (tag, a) = pending
        val snap = runCatching { audioManager?.let { VoipEndProbe.capture(it, strict = true) } }
            .onFailure(::reportSnapshotFailure).getOrNull()
        if (snap == null) { dropHeldTap(TapDrop.NEW_CALL); judge.reject(tag, a); return }
        if (snap.mode != AudioManager.MODE_NORMAL || snap.voiceCallPlayers == 0 || snap.voiceCommRecorders == 0) {
            clearNormalCandidate()
            return
        }
        observeTracks(snap.vcSig)
        if (!judge.accept(tag, a)) return
        checkTapOwner(a)
        liveUnread.note(service, a.read)
        val judgeMemo = judge.candidate.judgeMemo
        if (a.owners != null && !a.contextOnly && judgeMemo.admitSource(a.read.source)) {
            judge.sayDaily(VoipOwnersReader.sourceLine(judge.candidate.tries, a.read.source))
        }
        judge.sayOwners(SafeLine.of(VoipLines.DET_VOICE_AUDIO, Arg.line(VoipEndProbe.line(snap)), Arg.flag(callActive), Arg.line(a.line())))
        judgeNormalCandidate(a, tag)
    }

    private fun judgeNormalCandidate(a: VoipJudgeLookup.Answer, tag: VoipJudgeCandidate.Tag) {
        val carrier = !VoipTelephonyGate.mayStartNow(context)
        val verdict = when {
            a.owners == null -> null
            else -> VoipNormalModePolicy.judge(
                mode = AudioManager.MODE_NORMAL, carrierCallUp = carrier, callActive = callActive,
                vcPlayerPackages = a.players, vcRecorderPackages = a.recorders,
                heldMs = android.os.SystemClock.elapsedRealtime() - normalCandidateSince,
                evidence = a.evidence,
            )
        }
        AppLogger.i(TAG, "normal-mode voice audio verdict: $verdict (try ${judge.candidate.tries})")
        if (verdict != null && !carrier) {
            val effect = when {
                a.complete -> a.evidence?.acceptedEffect
                verdict == VoipNormalModePolicy.Verdict.START -> a.evidence?.fallbackCleanup
                else -> null
            }
            if (effect != null) {
                if (startWorker.post(Runnable {
                        runCatching { effect() }.onFailure { AppLogger.w(TAG, "judge evidence failed: ${it.javaClass.simpleName}") }
                    }) && a.complete) judge.candidate.judgeMemo.pairWasNoted(a.evidence)
            }
        }
        when (judge.verdict(tag, a, verdict, true)) {
            VoipNormalModePolicy.JudgeNext.STARTED -> {
                if (heldTap != null && !promptStillPresent()) dropHeldTap(TapDrop.NEW_CALL)
                val tapForThis = heldTap != null
                clearNormalCandidate(keepTap = true)
                startAppCall(viaNormalMode = true, tapAnswers = tapForThis)
            }
            VoipNormalModePolicy.JudgeNext.FINAL -> resolveHeldTap(atDeadline = false)
            else -> Unit // The driver owns all posts.
        }
    }

    /** A normal-mode call is up: end it once the call-voice audio has been gone for the debounce. */
    private fun watchNormalModeCall(snap: VoipEndProbe.Snapshot) {
        val ended = VoipNormalModePolicy.shouldEnd(snap.mode, snap.voiceCallPlayers, snap.voiceCommRecorders)
        if (!ended) {
            if (handler.hasCallbacks(normalEndRunnable)) {
                handler.removeCallbacks(normalEndRunnable)
                endSeen.clear()
                AppLogger.i(TAG, "Call-voice audio came back inside the debounce — the normal-mode call continues")
            }
            return
        }
        if (!handler.hasCallbacks(normalEndRunnable)) {
            endSeen.mark()
            handler.postDelayed(normalEndRunnable, VoipNormalModePolicy.END_DEBOUNCE_MS)
        }
    }

    private val normalEndRunnable: Runnable = Runnable {
        val am = audioManager ?: return@Runnable
        val snap = runCatching { VoipEndProbe.capture(am) }.getOrNull() ?: return@Runnable
        if (normalModeCall && VoipNormalModePolicy.shouldEnd(snap.mode, snap.voiceCallPlayers, snap.voiceCommRecorders)) {
            AppLogger.i(TAG, "Call-voice player and recording are both gone — ending the normal-mode call")
            endCallRunnable.run()
        } else {
            endSeen.clear()   // voice audio is back: the end was not one
        }
    }

    /** The stop line of a normal-mode call. The capture's own peak levels follow in "App-call capture health". */
    private fun logNormalModeStopped() {
        val seconds = (android.os.SystemClock.elapsedRealtime() - normalModeStartedAt) / 1000
        CallEndLog.record(context, judge.carry(SafeLine.of(VoipLines.DET_NORMAL_STOPPED, Arg.seconds(seconds))))
    }

    /** Starts watching, if the feature is on. Idempotent. */
    fun start() {
        if (registered || audioManager == null) return
        if (!AppPreferences(context).isVoipRecordingEnabled()) return
        startWorker.start()
        VoipStartRecovery.onRecorderReady = { w -> handler.post { onRecorderBack(w) } }
        VoipJudgePull.onHostConnected = hostBackHook
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeSubscription == null) {
                modeSubscription = ModeChangeSubscription(audioManager, executor, ::onModeChanged)
            }
            // Registered on every version: on API 30 it is the only trigger, and above it is a cheap
            // backstop in case a mode change is ever missed.
            audioManager.registerAudioPlaybackCallback(playbackTrigger, handler)
            audioManager.registerAudioRecordingCallback(recordingTrigger, handler)
            AppPreferences(context).registerChangeListener(marksListener)
            registered = true
            VoipArmState.onRegistered()
            // Sweep H3: the call-session manager ends an app call for an answered phone call in process, not by a service start
            // that may reach a detector that has not synced. Posted: the detector's state belongs to the main thread.
            VoipArmState.abortForCarrierCall = {
                // On the main thread (the phone-state broadcast) it runs now, so it is done before the phone-call service's start,
                // which reaches the same looper later. From any other thread it is posted.
                // Answers whether it ended a held app call; null when posted (not run yet, so not known).
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    abortForCarrierCall()
                } else {
                    handler.post { abortForCarrierCall() }
                    null
                }
            }
            AppLogger.i(TAG, "VoIP call detection active")
            // G03-B r2 (M1): the ignore check at a call's start may not load the number data on main; warm it on IO now.
            com.baba.callvault.utils.NumberDataWarmup.request(context)
            runCatching { audioManager.mode }.onFailure(::reportSnapshotFailure).getOrNull()?.let { evaluate(it) }
            // A normal-mode call already in progress too (C9): registering delivers no current state, so a steady
            // LINE call would otherwise wait for its next player or recorder change.
            watchNormalMode()
        }.onFailure {
            AppLogger.w(TAG, "Could not start VoIP detection: ${it.message}")
            // Always on (G12-A1, design §2.3): the class only, never the message.
            TransportTimeline.event(context, SafeLine.of(VoipLines.DET_COULD_NOT_START, Arg.cls(it)))
        }
    }

    /** Stops watching and ends any in-flight recording. Idempotent. */
    fun stop() {
        if (heldTap != null) {
            CallEndLog.record(context, SafeLine.of(VoipLines.DET_TAP_DETECTION_STOPPED))
        }
        heldTap = null
        handler.removeCallbacks(heldTapDeadline)
        handler.removeCallbacks(debouncedEndRunnable)
        handler.removeCallbacks(tailRecheck)
        observedOwner = null
        judge.candidateEnded(stopping = true)
        normalCandidateSince = 0L
        handler.removeCallbacks(normalEndRunnable)
        carrierEpisode = VoipStrayStartPolicy.Latch()
        if (callActive) endCallRunnable.run()
        endEpisode()
        VoipStartRecovery.onRecorderReady = null
        VoipJudgePull.clearIfMine(hostBackHook)
        AppPreferences(context).unregisterChangeListener(marksListener)
        coldFailures = 0
        startWorker.stop()
        handler.removeCallbacks(probeHeartbeat)
        heartbeatScheduled = false
        if (!registered || audioManager == null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                modeSubscription?.cancel()
            }
            audioManager.unregisterAudioPlaybackCallback(playbackTrigger)
            audioManager.unregisterAudioRecordingCallback(recordingTrigger)
        }
        modeSubscription = null
        registered = false
        VoipArmState.abortForCarrierCall = null
        VoipArmState.onUnregistered()
        AppLogger.i(TAG, "VoIP call detection stopped")
    }

    /** The owner (the keep-alive service) is gone: stop, and never start the worker again (checklist 9). */
    fun destroy() {
        stop()
        startWorker.destroy()
    }

    /** Re-reads the preference: starts watching when switched on, stops when switched off. */
    fun sync() {
        if (AppPreferences(context).isVoipRecordingEnabled()) start() else stop()
    }

    private companion object {
        const val TAG = "CV:VoipDetect"

        /** Looked at just after the carrier-episode tail, never on its edge. */
        const val TAIL_RECHECK_SLACK_MS = 50L

        /** #53 diagnostic: heartbeat while a call is up, and how long to keep logging after it ends. */
        const val PROBE_HEARTBEAT_MS = 5_000L
        const val PROBE_TAIL_MS = 60_000L

        /**
         * How long an app call may stay held for a carrier call before it is finalised anyway.
         *
         * Generous, because a genuinely long phone call taken in the middle of an app call is normal
         * and cutting it short would lose the second half. Bounded, because the held recording is
         * holding an encoder, a muxer and the output fd the entire time.
         */
        const val SUSPEND_MAX_MS = 45L * 60L * 1000L


        /** The longest a Record tap is held for the first check: the hold, then every fast judge (G07-B r2, H1). */
        const val TAP_HOLD_MAX_MS = VoipNormalModePolicy.HOLD_MS + VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES * VoipNormalModePolicy.JUDGE_RETRY_MS
    }
}
