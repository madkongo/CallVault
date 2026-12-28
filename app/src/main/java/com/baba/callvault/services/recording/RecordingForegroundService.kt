/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import com.baba.callvault.integrations.scrcpy.AudioSettingResolver
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.CallLog
import android.telephony.PhoneNumberUtils
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.settings.DistributionFreeze
import com.baba.callvault.data.calls.PhoneCallMatch
import com.baba.callvault.data.calls.PhoneCallReader
import com.baba.callvault.data.calls.SimLabels
import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.services.recording.verdict.CallConnection
import com.baba.callvault.services.recording.verdict.CallVerdict
import com.baba.callvault.services.recording.verdict.Connection
import com.baba.callvault.services.recording.verdict.EndMicRead
import com.baba.callvault.services.recording.verdict.FinishState
import com.baba.callvault.services.recording.verdict.NearChannel
import com.baba.callvault.services.recording.verdict.VerdictNotice
import com.baba.callvault.data.health.CapturedCaptureLevels
import com.baba.callvault.server.DaemonSessionOwnership
import com.baba.callvault.data.health.DeadChannelTally
import com.baba.callvault.data.health.SetupFingerprint
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.data.health.record
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.CaptureSilence
import com.baba.callvault.server.LiveCaptureZeroRun
import com.baba.callvault.system.health.MicPrivacy
import com.baba.callvault.system.health.blockedOrNull
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.waveform.WaveformDrawWorker
import com.baba.callvault.transcription.TranscriptionScheduler
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.transcripts.SpeakerTurnsRepository
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.services.recording.handoff.LateFinishSteps
import com.baba.callvault.services.recording.handoff.ServiceForegroundPolicy
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.HONOR_DIALER_TEMPLATE
import com.baba.callvault.utils.HonorCallStart
import com.baba.callvault.utils.LateNumberFromLog
import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.utils.RedirectedCall
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.RecordingFileNameFormatter
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.diagnostics.SpeakerTrackLog
import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.system.diagnostics.ProbePath
import com.baba.callvault.system.storage.FreeSpaceMonitor
import com.baba.callvault.system.storage.FreeSpacePolicy
import com.baba.callvault.system.storage.MinDurationPolicy
import com.baba.callvault.system.storage.WaitingNote
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.transcripts.FlagRepository
import com.baba.callvault.data.transcripts.CapturedSpeakerTurns
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.handoff.HandoffReceiver
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.DecisionLines
import com.baba.callvault.utils.safelog.templates.UiLines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import java.util.Date

/**
 * RecordingForegroundService is the long-running foreground service that
 * manage the audio-recording pipeline.
 *
 * The service has two visible states:
 *  - **Standby** – call is active but auto-record is disabled; a notification prompts the user.
 *  - **Recording** – audio pipeline is running; a "Stop" action is shown.
 *
 * @see <a href="https://developer.android.com/guide/components/foreground-services#background-start-restriction">Foreground Service Restrictions (Android 12+)</a>
 * @see <a href="https://developer.android.com/about/versions/14/changes/fgs-types-required">FGS Type Requirements (Android 14+)</a>
 */
class RecordingForegroundService : Service() {
    companion object {
        /** Reads of the call log while waiting for the just-ended call's entry (Honor preset, #56): 8 × 500 ms. */
        private const val HONOR_LOG_ATTEMPTS = 8
        private const val HONOR_LOG_RETRY_MS = 500L
        /** Tries at [HONOR_LOG_RETRY_MS] for this call's entry: it is written as the call ends, normally within a second. */
        private const val REDIRECT_LOG_ATTEMPTS = 6
        /** Tries at [HONOR_LOG_RETRY_MS] for a late-number lookup: as many as the old lookup's 4 × 400 ms, rounded up. */
        private const val LATE_NUMBER_LOG_ATTEMPTS = 4

        /** Call-log tries (at [HONOR_LOG_RETRY_MS]) for the carrier row of a silent self-managed-looking call, ~15 s. */
        private const val SELF_MANAGED_LOG_ATTEMPTS = 30

        /** Slack for a switch queued inside [WifiCallRoute.SWITCH_WINDOW_MS] to reach the release. */
        private const val SWITCH_QUEUE_GRACE_MS = 1_000L

        /** How far into a call the one read of "who else is recording" is made (BabApps #410): after our own capture has registered. */
        private const val OTHER_RECORDERS_SAMPLE_SECOND = 6

        /** How long the call's finish waits for the route's last tick to end (r5 M2): one binder call or one K1 poll is under this. */
        private const val ROUTE_STOP_WAIT_MS = 3_000L

        /** How long the call log is waited for, at most, to tell whether an outgoing call connected (BabApps #432). */
        private const val CALL_LOG_CONNECTION_BOUND_MS = 2_000L

        /** How long a start waits for the last call's capture to stop (W1-G02 4c: the call-start deadline's default). */
        private const val CAPTURE_STOPPED_WAIT_MS = 3_000L
        private const val CALL_LOG_RETRY_MS = 400L

        /** The most the after-call step waits for the end-of-call mic read (it was started at stop). */
        private const val END_MIC_JOIN_MS = 8_000L

        /** The two live zero runs are read once per tick: a second ask within this reuses the answer. */
        private const val RUNS_REUSE_MS = 500L
        private const val CALL_LOG_LOOKBACK_MS = 60_000L

        private const val TAG = "CV:RecordingForegroundService"

        // -- Intent action for controlling and initializing the service lifecycle. --

        /** Intent action sent to this service to initialize the service and immediately start a new recording session. */
        const val ACTION_START_RECORDING = "com.baba.callvault.START_RECORDING"

        /** Intent action sent to this service to initialize and prepare the recording session in standby mode. */
        const val ACTION_STANDBY = "com.baba.callvault.STANDBY"

        /** With [ACTION_STANDBY]: a call the user's rules skipped; the standby goes on the quiet channel (#375). */
        const val EXTRA_QUIET_STANDBY = "com.baba.callvault.EXTRA_QUIET_STANDBY"

        /** Intent action sent to this service to stop the current recording session and kill the service. */
        const val ACTION_STOP_RECORDING = "com.baba.callvault.STOP_RECORDING"

        // -- Intent action for controlling an active recording session with notifications. --

        /** Intent action sent to this service to pause the current recording. */
        const val ACTION_PAUSE_RECORDING = "com.baba.callvault.PAUSE_RECORDING"

        /** Intent action sent to this service to resume the current recording. */
        const val ACTION_RESUME_RECORDING = "com.baba.callvault.RESUME_RECORDING"

        /** Marks the current moment in the recording, from the ongoing notification. */
        const val ACTION_FLAG_MOMENT = "com.baba.callvault.FLAG_MOMENT"


        /**
         * Intent action sent by the standby notification's "Record" button.
         */
        const val ACTION_MANUAL_START = "com.baba.callvault.MANUAL_START_RECORDING"

        /** Intent action sent to this service when the user dismisses the notification (Android 14+). */
        const val ACTION_NOTIFICATION_DISMISSED = "com.baba.callvault.SERVICE_NOTIFICATION_DISMISSED"

        /** True while the carrier call is recorded through the app-call capture (#45). */
        @Volatile
        var isAppMixSession: Boolean = false
            private set

        /**
         * Sweep M6: when (elapsedRealtime) this service last handled a call's START, MANUAL_START or STANDBY. The call-session
         * manager compares it with when Android took its start command, to tell a handled start from one that never arrived.
         */
        @Volatile
        var lastCallCommandHandledAtMs: Long = 0L

        /** One wait turn of the #469 hand-off (on its IO thread). Replaced in tests only, to drive a fake clock. */
        @Volatile
        internal var handOffSleep: (Long) -> Unit = { Thread.sleep(it) }
            internal set

        /** Test hook: told of [TEST_EVENT_WAIT_ENTERED] and [TEST_EVENT_ENDED_NOTICE], so a test waits on the event, not on time. */
        @Volatile
        internal var testEvents: ((String) -> Unit)? = null
        internal const val TEST_EVENT_WAIT_ENTERED = "carrier wait entered"
        internal const val TEST_EVENT_ENDED_NOTICE = "ended-by-new-call notice posted"
    }

    // ── Dependencies ──────────────────────────────────────────────────────────
    private lateinit var appPreferences: AppPreferences

    private lateinit var phoneNumberManager: PhoneNumberManager

    private lateinit var notificationHelper: RecordingNotificationHelper

    /** Scope for service lifecycle operations (binding, etc.) */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // ── Recording session state ────────────────────────────────────────────────────────

    /**
     * Set once the service has begun stopping, so nothing re-posts the notification it is removing.
     *
     * Without it, the stop path's own `currentState = Standby` re-posted "Call in progress — Press to
     * start recording" for a moment at the end of every recording, and a failed start's `finally`
     * re-promoted a service that had already called stopSelf (issue #31). Cleared by the next command.
     */
    @Volatile
    private var isShuttingDown = false

    /**
     * Whether this service's notification takes the place of "Ready to record calls" ([SharedStatusNotice]),
     * so a recorded call shows one notification instead of two.
     *
     * Not for a start ignored because the VoIP recorder already has the call: that notification is the
     * keep-alive's own VoIP recording notice, and replacing it with a carrier prompt would hide it. Not either
     * while the keep-alive's channel is blocked (#692): its "Ready" never shows, so it could never replace this
     * notice at the call's end. See [StatusNoticeSharing].
     */
    private var noticeSharing = StatusNoticeSharing.Mode.SHARED

    /** The current state of the service. */
    @Volatile
    private var currentState: RecordingServiceState = RecordingServiceState.Standby(null)
        set(value) {
            if (field != value) {
                val oldState = field
                field = value
                // Home's card follows the engine's own state, not the notification (UI-1).
                SharedStatusNotice.setLive(
                    SharedStatusNotice.Owner.CARRIER,
                    SharedStatusNotice.carrierLive(
                        isActive = value is RecordingServiceState.Active,
                        isPaused = (value as? RecordingServiceState.Active)?.isPaused == true,
                        recorderLostOrNeverStarted = daemonLossNotified || captureNeverStartedNotified,
                    ),
                )
                updateNotification()
                notificationHelper.handleStateChangeToasts(oldState, value)
            }
        }

    /**
     * Set true the moment a STOP is requested (call ended / explicit stop / service destroy). The
     * recording start path runs on a background coroutine and can block for tens of seconds while the
     * daemon cold-starts; a STOP that arrives during that window would otherwise be a no-op (no Active
     * engine yet), and the late start would turn the mic on AFTER the call with nothing to stop it. The
     * start path checks this flag (passed into [AudioRecordingEngine.startPipeline]) to abort, and a
     * belt-and-suspenders check tears down if the start completed just after the stop.
     */
    @Volatile
    private var stopRequested: Boolean = false

    /**
     * W3-G06 §2.2 (N2-017): the STOP count that a later START cannot reset, and the serial of the accepted START. A start's cancel
     * ([CallStartBudget.ended]) and the scoping of its shared clean-up (R3-M1) read these, never [stopRequested] alone.
     */
    private val serials = com.baba.callvault.server.CallStartSerials {
        AppPreferences(this).getRecordingState() == com.baba.callvault.data.RecordingState.STOPPED
    }

    /** The budget of the live start; a mid-call route switch ([startReplacement]) reuses it (same call, same serial, R3-L2). */
    @Volatile private var currentBudget: com.baba.callvault.server.CallStartBudget? = null

    /**
     * R3-M1: runs a SHARED write (the notice, the service state, stopping the service) only while [serial] is still the live
     * start; an earlier start unwinding after a STOP and a newer START never touches the newer one. Says so when it skips.
     */
    private inline fun ifStillCurrent(serial: Long, what: StartStep, block: () -> Unit) {
        if (serials.isCurrent(serial)) {
            block()
        } else {
            CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_NOT_LIVE, CallWords.serial(serial), CallWords.word(what.word)))
        }
    }

    /** The shared write a start skips when it is no longer the live one, as the line has always named it. */
    private enum class StartStep(val word: CallLines) {
        HANDOFF_SERVICE_STOP(CallLines.FGS_STEP_HANDOFF_STOP),
        ERROR_NOTICE_AND_STOP(CallLines.FGS_STEP_ERROR_NOTICE_STOP),
        ERROR_NOTICE(CallLines.FGS_STEP_ERROR_NOTICE),
        STANDBY_AND_STOP(CallLines.FGS_STEP_STANDBY_STOP),
    }

    /**
     * Position in the saved audio, for marks placed from the notification. Excludes paused time —
     * see [RecordingClock].
     */
    private val recordingClock = RecordingClock()

    // Both early ends suppress a second empty-file notice. Snapshot the cause separately for Home.
    @Volatile private var daemonLossNotified = false
    @Volatile private var handoffEnded = false

    /**
     * Late handoff finishes still running (review C110); the service leaves the foreground only when this is 0 and no
     * recording is in progress, so a second call that ends first cannot take the service down under a file still finishing.
     */
    private val lateFinishesPending = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Owns the late finishes. Deliberately NOT cancelled in [onDestroy]: a late finish owns a recording file (it closes the
     * descriptor and publishes), so a destroyed service must not cut it short. Each job is bounded (about 60 s) and ends by itself.
     */
    private val lateFinishScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The process's one finish worker (#279): each call's release and after-call steps, off the main thread, one call at a time. */
    private val callFinishQueue = CallFinishQueue.shared

    /** The "capture never started" notice has been shown for this session, so the end-of-call check does not repeat it. */
    @Volatile
    private var captureNeverStartedNotified: Boolean = false

    // ── Wi-Fi call route (#45) ─────────────────────────────────────────────────────

    private var routeWatcher: WifiCallRouteWatcher? = null

    /** The route's end for the call in progress: told the recorder's composite records (the `composite_trace` dump, null when unreadable). Run once, after the capture is released. */
    @Volatile private var routeFinish: ((String?) -> Unit)? = null

    /** The opt-out refusal of the shipped route is said once per call (r6 R2-M1). */
    @Volatile private var shippedOptOutTold = false

    /** Tells the call's route that the call is over (r5 M2): a tick still in flight posts no notice after the hang-up. */
    @Volatile private var routeEnd: (() -> Unit)? = null

    /** The highest request number the route has sent the recorder (r5 M6): a restarted route continues from it, so the recorder never answers REFUSED_STALE_SEQ to a new route of the same call. */
    @Volatile private var routePorts: com.baba.callvault.services.recording.callswitch.CarrierRoutePorts? = null

    /** #393 (G02-D3): the `cv-route` loop of this carrier call. Exists only when [CallSwitchEnable] is on; then it owns the call's route and [runSwitch] never runs. */
    @Volatile private var routeLoop: com.baba.callvault.services.recording.callswitch.RouteLoop? = null

    /** One-way latch: set when the app-call capture is chosen, cleared only by the next START. */
    @Volatile
    private var switchedToMix = false

    @Volatile
    private var lastRouteObservation: WifiCallRoute.Observation? = null

    /** This call's mode was seen in IN_CALL — the first half of the Samsung Wi-Fi-call flip (#45). */
    @Volatile private var inCallSeenThisCall = false

    /** This call's Wi-Fi proof and its always-on lines (#695); replaced at each START, read on `cv-route` only. */
    @Volatile private var wifiProof = newWifiProof()
    private fun newWifiProof() = WifiCallProof(log = { CallEndLog.decision(applicationContext, it) }, sinceStart = { android.os.SystemClock.elapsedRealtime() - captureStartedAt })

    /** When the carrier capture started (elapsedRealtime); the switch window counts from here. */
    @Volatile
    private var captureStartedAt = 0L

    /** The strongest audio route seen during this call (BabApps #416); folded from start, route events and the end. */
    @Volatile private var callRoute = CallAudioRoute.UNKNOWN

    /**
     * What the call itself turned up for a verdict (BabApps #409, #410, #416): whether the Microphone access toggle was off in a
     * reading taken DURING this call, who else was recording, whether it is the first call of this boot, and when the mic was
     * last muted or the call last on hold. Published as one immutable object by the call's own IO job, which only writes while
     * its [serial] is still the current call's; a late result of an earlier call can never label the next one.
     */
    private data class CallEvidence(
        val serial: Long = 0L,
        /** Which channel is the user's own side, read where the evidence is gathered (IO), never while the call is stopped on main. */
        val nearChannel: Int? = null,
        val nearSource: String = "unknown",
        val otherRecorders: List<String>? = null,
        val firstCallSinceBoot: Boolean? = null,
        val uptimeAtStartMs: Long = -1L,
        val micBlocked: Boolean = false,
        /** What the once-a-second mute and (only during a long zero run) hold sampling has seen (BabApps #416). */
        val guard: CallGuardSampler.Seen = CallGuardSampler.Seen(),
    )

    private val callEvidence = java.util.concurrent.atomic.AtomicReference(CallEvidence())
    private val callSerial = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * The in-call low-space watch (G16 §5.2, M7): made in [onCreate], started at each capture start with that call's serial, stopped
     * in the stop path and shut down in [onDestroy], never made again. Null only before onCreate.
     */
    private var spaceWatch: com.baba.callvault.system.storage.InCallSpaceWatch? = null

    /** The capture in progress was started by the answer wait on an active read (BabApps #432). */
    @Volatile private var startedAtAnswerThisCall = false

    /** The carrier capture was stopped and started again mid-call (a Wi-Fi switch): its clock is not the dial's. */
    @Volatile private var captureRestartedMidCall = false

    /** Wall-clock start of the capture in progress (epoch ms; 0 = unknown), so the status card can name a failed call by its time. */
    @Volatile private var captureStartedWallMs = 0L

    /** Guards [switchInProgress] and [stopDuringSwitch]; held only for a moment, never across I/O. */
    private val switchLock = Any()
    private var switchInProgress = false
    private var stopDuringSwitch = false

    /** True while a recording session object is present (initializing, active, or pending teardown). */
    private val hasSession: Boolean
        get() = currentState is RecordingServiceState.Active

    /**
     * Whether the VoIP recorder already owns this call, so the carrier path must stand down.
     *
     * **Deliberately inert unless VoIP recording is switched on.** A carrier recording that is wrongly
     * suppressed is a lost call — far worse than a spurious error notification — so a user who has not
     * enabled the VoIP feature keeps exactly today's behaviour, whatever their phone reports.
     *
     * With the feature on, two signals are accepted: our own VoIP recorder already running, and the
     * audio mode being `MODE_IN_COMMUNICATION`. The mode is the same discriminator the VoIP detector
     * itself uses (carrier calls are `MODE_IN_CALL`), and it covers the race where the telephony state
     * arrives before the VoIP recording has started — measured at ~230 ms on One UI.
     */
    private fun isVoipCallInProgress(): Boolean = RecordingPolicy.appCallLooksActive(
        voipEnabled = AppPreferences(this).isVoipRecordingEnabled(),
        voipRecording = VoipRecordingCoordinator.isRecording,
        // Asked of Telecom rather than of the audio mode: an IMS or Wi-Fi call can sit in
        // MODE_IN_COMMUNICATION too, and standing down for one loses the recording entirely.
        carrierCallUp = VoipTelephonyGate.managedCallInProgress(this),
        modeIsInCommunication = modeIsInCommunication(),
    )

    private fun modeIsInCommunication(): Boolean = runCatching {
        getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_IN_COMMUNICATION
    }.getOrDefault(false)

    /**
     * BabApps #469: the START's answer to "does the app-call path own this call?". The wide read ([isVoipCallInProgress]) only
     * says it LOOKS like an app call; standing down also needs the receiver proven ([VoipArmState], Q34), else the call is handed
     * over. Returns the always-on line for every branch except the plain phone call; the caller writes it off the main thread,
     * after the foreground post (Kotlin L3), so no file write runs before `startForeground`.
     */
    private fun appCallAtStart(): Pair<RecordingPolicy.AppCallAtStart, SafeLine?> {
        val voipEnabled = AppPreferences(this).isVoipRecordingEnabled()
        val recording = VoipRecordingCoordinator.isRecording
        val arm = VoipArmState.snapshot()
        val verdict = RecordingPolicy.appCallAtStart(
            voipEnabled = voipEnabled,
            voipRecording = recording,
            carrierCallUp = VoipTelephonyGate.managedCallInProgress(this),
            modeIsInCommunication = modeIsInCommunication(),
            armPhase = arm.phase,
        )
        if (verdict == RecordingPolicy.AppCallAtStart.CARRIER) return verdict to null
        val decided = CallWords.word(if (verdict == RecordingPolicy.AppCallAtStart.STAND_DOWN) CallLines.FGS_DECIDED_STAND_DOWN else CallLines.FGS_DECIDED_HAND_OFF)
        val holds = CallWords.word(
            when (arm.phase) {
                VoipArmState.Phase.ARMED -> CallLines.FGS_HOLDS_ARMED
                VoipArmState.Phase.EXCLUDED_BY_RULE -> CallLines.FGS_HOLDS_EXCLUDED
                VoipArmState.Phase.IDLE -> CallLines.FGS_HOLDS_NONE
            },
        )
        return verdict to SafeLine.of(CallLines.FGS_APPCALL_START, decided, Arg.flag(recording), Arg.flag(arm.registered), holds)
    }

    /**
     * One always-on line written off the main thread (Kotlin L3). ATOMIC: it starts even if the service is destroyed (and its scope
     * cancelled) right after, and the write itself does not suspend, so the line is never lost to a quick stop.
     */
    private fun logOffMain(line: SafeLine) {
        serviceScope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) { CallEndLog.record(applicationContext, line) }
    }

    /**
     * #469: the hand-off running for this service's START, null when none. A START while it runs is the same call only while no STOP
     * came after the hand-off began ([stopsAtStart]); a START after a STOP is the next call and is handled (review L1). [serial] scopes
     * the hand-off's own service stop: a newer accepted START is never stopped by an older hand-off (R3-M1, Kotlin L1).
     */
    private class HandOffRun(val serial: Long, val stopsAtStart: Long)

    /** Written and cleared on the main thread only. */
    @Volatile private var handOff: HandOffRun? = null

    /** W3-G06 §2.8: the serial of the start waiting for the recorder, 0 when none waits. Main writes it only through [carrierWaitFor]'s callback. */
    @Volatile private var carrierWaitSerial = 0L

    /** Makes a START's acceptance and a start's final Active write one step each against the other (general L2). */
    private val startLock = Any()

    /** Sources a carrier-wait nudge reads, kept to see a change between turns. */
    @Volatile private var lastTransport: String? = null

    /**
     * W3-G06 §2.8: the carrier wait for this START. Reads RFS's own session (the [budget], a STANDBY while waiting), the device-wide
     * call state, and, right before a late start, the gate: no app-call recording, not an app call by the wide read (C1), and
     * Telecom reporting a managed call (R31-L2).
     */
    private fun carrierWaitFor(budget: com.baba.callvault.server.CallStartBudget): CarrierRecorderWait = CarrierRecorderWait(
        budget = budget,
        line = ::readCallLine,
        // A STANDBY for a new call ends the wait through the budget (a new serial, general M3).
        newCallAnnounced = { false },
        bringUp = { b -> com.baba.callvault.server.BringUpDeadline.withStop(b::ended) { RecorderBackend.ensureRunning(this) } },
        connected = { com.baba.callvault.server.RecorderConnection.isConnected },
        nudged = ::transportChanged,
        gate = ::lateStartGate,
        clock = android.os.SystemClock::elapsedRealtime,
        sleep = { Thread.sleep(it) },
        log = { CallEndLog.record(applicationContext, it) },
        onWaiting = { waiting ->
            carrierWaitSerial = if (waiting) budget.serial else 0L
            if (waiting) testEvents?.invoke(TEST_EVENT_WAIT_ENTERED)
        },
    )

    /** The device-wide call state (never a per-subscription instance); a missing permission or a throw is UNREAD. A debug fault may fix it. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun readCallLine(): CarrierRecorderWait.Line {
        com.baba.callvault.server.DebugFaults.current().text(com.baba.callvault.server.DebugFaults.Fault.CARRIER_CALL_STATE)?.let { forced ->
            return when (forced) {
                "offhook" -> CarrierRecorderWait.Line.OFFHOOK
                "idle" -> CarrierRecorderWait.Line.IDLE
                "ringing" -> CarrierRecorderWait.Line.RINGING
                else -> CarrierRecorderWait.Line.UNREAD
            }
        }
        return runCatching {
            when (getSystemService(android.telephony.TelephonyManager::class.java)?.callState) {
                android.telephony.TelephonyManager.CALL_STATE_OFFHOOK -> CarrierRecorderWait.Line.OFFHOOK
                android.telephony.TelephonyManager.CALL_STATE_RINGING -> CarrierRecorderWait.Line.RINGING
                android.telephony.TelephonyManager.CALL_STATE_IDLE -> CarrierRecorderWait.Line.IDLE
                else -> CarrierRecorderWait.Line.UNREAD
            }
        }.getOrDefault(CarrierRecorderWait.Line.UNREAD)
    }

    /** Null when a late carrier start may open now; otherwise why not. */
    private fun lateStartGate(): CarrierRecorderWait.GateBlock? = when {
        VoipRecordingCoordinator.isRecording -> CarrierRecorderWait.GateBlock.APP_CALL_RECORDED
        isVoipCallInProgress() -> CarrierRecorderWait.GateBlock.LOOKS_LIKE_APP_CALL
        VoipTelephonyGate.managedCallOrNull(this) != true -> CarrierRecorderWait.GateBlock.TELECOM_NO_CALL
        else -> null
    }

    /** True when Wi-Fi or either debugging switch changed since the last turn (a reason to retry at once). */
    private fun transportChanged(): Boolean {
        val now = runCatching {
            val cr = contentResolver
            val wifi = getSystemService(android.net.ConnectivityManager::class.java)?.let { cm ->
                cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
            }
            "${com.baba.callvault.integrations.adb.WirelessDebuggingReading.rawAppOr(this, -1)}/${android.provider.Settings.Global.getInt(cr, android.provider.Settings.Global.ADB_ENABLED, -1)}/$wifi"
        }.getOrNull() ?: return false
        val before = lastTransport
        lastTransport = now
        return before != null && before != now
    }

    /**
     * BabApps #469: the call looks like an app call and no app-call recorder has it. Start the keep-alive plainly (its `sync()`
     * starts the detector, which applies the user's per-app rules) and wait, bounded and stop-aware, for the proof. Proven: stand
     * down, logged. Not proven: NO phone-call capture (recording is both sides or nothing), one always-on line with the reason, and
     * the notice when the user's settings say this call should have been recorded. Never a quiet return.
     */
    private fun handOffAppCall() {
        // Only a STOP after this START ends the wait (a STOP left over from the previous call does not). The hand-off takes a serial,
        // so its clean-up never stops a newer start (R3-M1).
        val run = HandOffRun(serials.onAcceptedStart(android.os.SystemClock.elapsedRealtime()).serial, serials.stopCount)
        handOff = run
        val startedAtMs = android.os.SystemClock.elapsedRealtime()
        // M1: whether the user is told is decided at the call's end, never at the end of this wait.
        val watchToken = AppCallMissWatch.onHandOffStarted(applicationContext, startedAtMs)
        serviceScope.launch(Dispatchers.IO) {
            try {
                // Round 4b: on disk before the wait begins, so a restart during the call is still decided (and told).
                AppCallMissWatch.persistStarted(applicationContext, watchToken, startedAtMs)
                val outcome = AppCallHandOff(
                    startKeepAlive = ::startKeepAliveForHandOff,
                    voipRecording = { VoipRecordingCoordinator.isRecording },
                    arm = VoipArmState::snapshot,
                    stopped = { serials.stopCount != run.stopsAtStart },
                    clock = android.os.SystemClock::elapsedRealtime,
                    // R2-M1: each wait turn also reads the call evidence (one binder call), so an unanswered ring-out is told apart.
                    sleep = { ms ->
                        AppCallMissWatch.sample(watchToken)
                        handOffSleep(ms)
                    },
                ).run()
                reportHandOff(outcome)
                AppCallMissWatch.onHandOffEnded(watchToken, outcome)
            } finally {
                withContext(Dispatchers.Main + NonCancellable) {
                    ifStillCurrent(run.serial, StartStep.HANDOFF_SERVICE_STOP) { stopRecordingSessionAndService() }
                    // Cleared after the stop, on main, and only if it is still this run: no START slips in between (L1).
                    if (handOff === run) handOff = null
                }
            }
        }
    }

    /** Whether a START is the same call as the running hand-off: one runs and no STOP came since it began. */
    private fun sameCallAsHandOff(): Boolean = handOff?.let { serials.stopCount == it.stopsAtStart } ?: false

    private fun startKeepAliveForHandOff(): AppCallHandOff.KeepAliveStart = when {
        DaemonKeepAliveService.startOnce(applicationContext, retryAttempt = 0) -> AppCallHandOff.KeepAliveStart.ACCEPTED
        DaemonKeepAliveService.leftToSwitch(fromSwitch = false) -> AppCallHandOff.KeepAliveStart.SWITCH_RUNNING
        else -> AppCallHandOff.KeepAliveStart.REFUSED
    }

    private fun reportHandOff(outcome: AppCallHandOff.Outcome) {
        val line: SafeLine = AppCallHandOff.line(outcome)
        CallEndLog.record(applicationContext, line)
    }

    /**
     * Review N29: with app-call recording off, a self-managed call (Meet and the like) raises OFFHOOK and a phone-call
     * recording starts for it anyway. That is deliberate (not suppressed, so no real carrier call can be lost); the
     * recording will probably be silent, which the end-of-call silence check flags. This only says so in the
     * always-on log, so the later "silent call" notice can be explained.
     */
    /** The running recording was started for a call named self-managed (audit #9); read at the end, per call. */
    @Volatile private var selfManagedStart = false

    private fun logSelfManagedStart(manual: Boolean) {
        selfManagedStart = false
        runCatching {
            val managed = VoipTelephonyGate.managedCallOrNull(this)
            val mode = getSystemService(AudioManager::class.java)?.mode
            val voipEnabled = AppPreferences(this).isVoipRecordingEnabled()
            // N2-059 (G03 §5.4): LOGGING ONLY, off the main thread, after the start; says whether a hold WOULD have applied.
            if (!voipEnabled) com.baba.callvault.services.call.SelfManagedHoldProbe.noteAtOffhook(applicationContext, serviceScope, managed, mode)
            if (RecordingPolicy.startsForSelfManagedCall(
                    voipEnabled = voipEnabled,
                    telecomReadable = managed != null,
                    managedCallUp = managed == true,
                    modeIsInCommunication = mode == AudioManager.MODE_IN_COMMUNICATION,
                )
            ) {
                selfManagedStart = true
                CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_SELF_MANAGED_START, Arg.flag(manual)))
            }
        }
    }

    /** True only if the pipeline is actively reading and capturing audio. */
    private val isCurrentlyRecording: Boolean
        get() = (currentState as? RecordingServiceState.Active)?.engine?.let { e ->
            // Local mode: the pipe-read job reflects liveness. Daemon mode / resilient handoff mode: there
            // is no local job, so consult the mode flags instead (else this is always false while recording).
            e.audioPipeReadJob?.isActive == true || e.daemonRecording || e.handoffRecording
        } == true

    // ── Service lifecycle ──────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        notificationHelper = RecordingNotificationHelper(this)
        notificationHelper.createNotificationChannels()

        appPreferences = AppPreferences(this)
        phoneNumberManager = PhoneNumberManager.getInstance(this)
        spaceWatch = com.baba.callvault.system.storage.InCallSpaceWatch.forService(applicationContext, serviceScope)

        AppLogger.d(TAG, "RecordingForegroundService initialized")
    }

    // No binding. This is a fully command-based service. All interactions are via startService with intent actions.
    /** Its error texts follow the app's language, not only the phone's (BabApps item 123). */
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(LocalizedContext.of(newBase))

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Entry point for intent-based commands (START / MANUAL_START / STOP).
     *
     * Returns [Service.START_NOT_STICKY] so Android does not auto-restart the service after a process
     * kill; recording must always be explicitly triggered by an active call.
     *
     * @param intent  The intent carrying the action constant.
     * @param flags   Standard Android service start flags.
     * @param startId Unique ID for this start request (not used; state is managed manually).
     * @return [Service.START_NOT_STICKY].
     */
    /**
     * The second fence for a notification button on API 30 (W3-G13 §2.1, §16.4; N2-027): Stop, Pause and Resume that reach this
     * service from the notification while the phone reads locked are not applied. The button itself opens the unlock step on
     * API 30, so this only meets a tap that bypassed it; the unlock step's own send carries EXTRA_VIA_UNLOCK and is never held.
     * A locked read waits once (the unlock lag), then applies on a positive unlocked read, else refuses and puts the notice back.
     * Returns true when the command was held back. The `isDeviceLocked` read is one binder call on the main thread, API 30 only,
     * only for a notification tap, never on a call-start or hang-up path: the one accepted exception to checklist Q8.
     */
    private fun heldByLockFence(intent: Intent?, flags: Int, startId: Int): Boolean {
        val action = intent?.action ?: return false
        val verdict = LockedActionFence.judge(
            Build.VERSION.SDK_INT, action,
            intent.getBooleanExtra(LockScreenActions.EXTRA_FROM_NOTIFICATION, false),
            intent.getBooleanExtra(LockScreenActions.EXTRA_VIA_UNLOCK, false),
        ) { LockState.read(this) }
        if (verdict == LockedActionFence.Verdict.APPLY) return false
        val kind = LockScreenActions.kindOf(action) ?: return false
        LockedActionSettle(this).settle({ LockState.read(this) }) { unlocked ->
            if (unlocked) {
                AppLogger.i(TAG, SafeLine.of(UiLines.LOCK_FENCE_SETTLED, Arg.code(kind)).render())
                intent.putExtra(LockScreenActions.EXTRA_VIA_UNLOCK, true)
                onStartCommand(intent, flags, startId)
            } else {
                AppLogger.w(TAG, SafeLine.of(UiLines.LOCK_FENCE_REFUSED, Arg.code(kind)).render())
                if (hasSession || isCurrentlyRecording || currentState.metadata != null) updateNotification() else stopSelf(startId)
            }
        }
        return true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (heldByLockFence(intent, flags, startId)) return START_NOT_STICKY
        val action = intent?.action
        if (action == ACTION_NOTIFICATION_DISMISSED && !RecordingCommandPolicy.repostDismissed(stopRequested)) {
            isShuttingDown = true; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY
        }
        if (action == ACTION_START_RECORDING || action == ACTION_STANDBY) SimNotice.read(intent)
        if (action == ACTION_START_RECORDING || action == ACTION_MANUAL_START || action == ACTION_STANDBY) {
            lastCallCommandHandledAtMs = android.os.SystemClock.elapsedRealtime()   // M6: the start command arrived here
        }
        val quietStandby = action == ACTION_STANDBY && intent?.getBooleanExtra(EXTRA_QUIET_STANDBY, false) == true

        var currentMeta = currentState.metadata

        // Parse metadata if present in the intent (START/STANDBY)
        if (intent != null) {
            // IntentCompat, not the typed platform call. The typed `getParcelableExtra(name, Class)`
            // has a platform bug on Android 13 (T) where it returns null for a custom Parcelable
            // even though the extra is present, because the extras are unparcelled with the wrong
            // class loader. Here that meant the metadata silently fell back to the previous value:
            // a recording could carry the wrong call's details, or fail to stop when the call ended.
            //
            // The androidx shim picks the working path per API level, so this is the one call that
            // is correct on every version. Fixed upstream in ShizuCallRecorder for the same reason.
            val newMetadata = IntentCompat.getParcelableExtra(
                intent,
                RecordingMetadata.EXTRA_METADATA,
                RecordingMetadata::class.java,
            )
            if (newMetadata != null) {
                currentMeta = newMetadata
            }
        }

        // Whether this command posts first, just acts, or has no call behind it at all. See
        // [RecordingCommandPolicy]: a STOP that posted on its way out could land after "Ready" and stay in the
        // shade, and every action on that leftover started a service with no call that never went away.
        val hasCall = hasSession || isCurrentlyRecording || currentMeta != null
        // Asked once, with the opening post, so the notice and the decision below cannot disagree.
        var appCall = RecordingPolicy.AppCallAtStart.CARRIER
        when (RecordingCommandPolicy.handling(action, hasCall)) {
            RecordingCommandPolicy.Handling.END_ORPHAN -> {
                AppLogger.i(TAG, "'$action' arrived with no call in progress; ending this service instead of re-posting")
                val claimed = SharedStatusNotice.isHeldBy(SharedStatusNotice.Owner.CARRIER)
                stopRecordingSessionAndService()
                // Nothing was claimed by this instance, so the release above told nobody — but a leftover
                // recording notification may be what the user just touched. Put "Ready" back regardless.
                if (!claimed) SharedStatusNotice.requestRefresh()
                return START_NOT_STICKY
            }
            RecordingCommandPolicy.Handling.HANDLE_ONLY -> {
                // A new command means this instance is in use again, even if it had started to stop.
                isShuttingDown = false
            }
            RecordingCommandPolicy.Handling.POST_THEN_HANDLE -> {
                isShuttingDown = false
                appCall = postOpeningNotice(action, currentMeta, quietStandby)
            }
        }

        when (action) {
            ACTION_START_RECORDING, ACTION_MANUAL_START -> {
                if (RecordingCommandPolicy.isDuplicateStart(
                        hasSession = hasSession,
                        isCurrentlyRecording = isCurrentlyRecording,
                        isStarting = currentState is RecordingServiceState.Starting,
                        stopRequested = stopRequested,
                    )
                ) {
                    AppLogger.w(TAG, "Start request ignored. A session is already on-going or still starting.")
                    return START_NOT_STICKY
                }

                // A VoIP call can raise the TELEPHONY state too, so this carrier path is asked to record
                // a call the VoIP path is already recording. Seen on One UI: a WhatsApp call reported
                // OFFHOOK, this service created a second file (named from the CALL LOG, so with an
                // unrelated contact's name), the daemon refused with "already recording", and the empty
                // file became an error notification — while the VoIP recording itself was perfectly fine.
                // Checked here rather than at OFFHOOK because the telephony state arrives ~230 ms BEFORE
                // the VoIP call is detected, so there is nothing to see yet at that point.
                if (sameCallAsHandOff()) {
                    CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_SECOND_START_IGNORED))
                    return START_NOT_STICKY
                }
                if (appCall == RecordingPolicy.AppCallAtStart.HAND_OFF) {
                    // #469: it looks like an app call, but no app-call recorder has it. Hand it over; never record it here.
                    handOffAppCall()
                    return START_NOT_STICKY
                }
                if (appCall == RecordingPolicy.AppCallAtStart.STAND_DOWN) {
                    // Stand down AND stop: the VoIP recorder owns this call, so this carrier service
                    // has nothing to record. Leaving it running kept its benign opening notice up as a
                    // foreground service for the whole call — and before the stand-aside notice, that
                    // was the actionable "Call in progress — Press to start recording" (#54). The
                    // no-session path below removes the foreground notice, hands "Ready" back to the
                    // keep-alive, and stops the service.
                    AppLogger.i(TAG, "Start request ignored: VoIP call, already handled by the VoIP recorder; standing the carrier service down (#54)")
                    stopRecordingSessionAndService()
                    return START_NOT_STICKY
                }


                logSelfManagedStart(action == ACTION_MANUAL_START)

                // At this point, we should already have the metadata from the intents, if it's missing, there's a logic error to be fixed.
                if (currentMeta == null) {
                    AppLogger.e(TAG, "Start request received without metadata. Cannot start recording session.")
                    notificationHelper.showErrorNotice(R.string.recording_unexpected_error, NoticeRoute.PHONE)
                    stopRecordingSessionAndService()
                    return START_NOT_STICKY // We won't reach this anyway.
                }

                // The call's key for the alert budget (W3-G12 §4.1): taken before anything of this call can post on the error channel.
                CallKeys.begin(NoticeRoute.PHONE)
                stopRequested = false
                // One step with the Active write's check (general L2, B1 L2): a start is accepted and marked Starting together.
                val budget = synchronized(startLock) {
                    serials.onAcceptedStart(android.os.SystemClock.elapsedRealtime()).also {
                        currentBudget = it
                        currentState = RecordingServiceState.Starting(currentMeta)
                    }
                }

                // IO dispatcher: AdbShell.ensureConnected + ScrcpyLauncher do real network I/O over the
                // ADB TLS socket (and block on a socket-readiness retry loop). Running on the main thread
                // throws NetworkOnMainThreadException and would ANR.
                serviceScope.launch(Dispatchers.IO) {
                    try {
                        // Recording always goes through the persistent daemon (commanded over binder, no ADB
                        // at record time — so we must NOT ensureConnected here, which would re-enable WD).
                        // AudioRecordingEngine ensures the daemon (transiently enabling WD only to relaunch it)
                        // and itself falls back to a direct ADB connection if the daemon is truly unavailable.
                        startNewRecordingSession(currentMeta, budget)
                    } catch (e: Exception) {
                        // Don't catch coroutine cancellations, they are used for cleanup. This creates a false error notification when everything's fine.
                        if (e is CancellationException) throw e

                        AppLogger.e(TAG, "Failed to start recording session.", e)
                        // Always on: with logging off a failed start left nothing to read (GH #89).
                        val startFailedLine: SafeLine = CallEndLog.startFailed(e, RecorderConnection.isConnected, com.baba.callvault.integrations.adb.AdbShell.adbdState().toString())
                        CallEndLog.decision(applicationContext, startFailedLine)
                        // Don't assert a cause here — this generic catch sees ALL start failures (daemon,
                        // ADB, storage, …). Prefixing "ADB connection failed" mislabels e.g. a SAF storage
                        // error as an ADB problem (real field report: "Unsupported mode: rw"). Just surface
                        // the technical detail; specific causes are reported via PipelineInitializationException.
                        ifStillCurrent(budget.serial, StartStep.ERROR_NOTICE_AND_STOP) {
                            notificationHelper.showErrorNotice(R.string.recording_error_start_failed, NoticeRoute.PHONE)
                            stopRecordingSessionAndService()
                        }
                    } finally {
                        // Shared state: only the live start may hand it back to Standby (R3-M1).
                        if (serials.isCurrent(budget.serial) && currentState is RecordingServiceState.Starting && !hasSession) {
                            currentState = RecordingServiceState.Standby(currentMeta)
                        }
                    }
                }
            }

            ACTION_STANDBY -> {
                val waitingSerial = carrierWaitSerial
                if (waitingSerial != 0L) {
                    // R31-M1 and general M3: a start is waiting for the recorder and a new call is announced. The STANDBY ends that
                    // start (a new serial, so its notice, state write and service stop are all skipped) and is then applied as
                    // usual: the new call keeps its Record notice.
                    synchronized(startLock) { serials.onNewCallAnnounced() }
                    CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_CARRIER_WAIT_STANDBY, CallWords.serial(waitingSerial)))
                }
                currentState = RecordingServiceState.Standby(currentMeta, quiet = quietStandby)
                serviceScope.launch(Dispatchers.IO) {
                    // Warm the persistent daemon at ring/dial so the call records instantly over binder.
                    // ensureServerRunning is a no-op when the binder is already connected (WD untouched); it
                    // only transiently re-enables WD to relaunch the daemon if it died, then turns WD back off.
                    AppLogger.i(TAG, "Entered standby for ${currentMeta?.direction} call; ensuring recorder daemon is running")
                    RecorderBackend.ensureRunning(this@RecordingForegroundService)
                }
            }

            ACTION_PAUSE_RECORDING -> {
                (currentState as? RecordingServiceState.Active)?.let {
                    if (!PausePolicy.accepts(it.engine.supportsPause)) {
                        // A stale notification button: Pause would only change the wording, the audio would go on.
                        AppLogger.w(TAG, "Pause ignored: this capture path cannot pause, the recording continues")
                        return START_NOT_STICKY
                    }
                    it.engine.isPaused = true
                    currentState = it.copy(isPaused = true)
                    // The clock has to follow, or every mark placed after a pause lands late in the
                    // finished file by exactly the length of that pause.
                    recordingClock.pause()
                }
            }

            ACTION_RESUME_RECORDING -> {
                (currentState as? RecordingServiceState.Active)?.let {
                    it.engine.isPaused = false
                    currentState = it.copy(isPaused = false)
                    recordingClock.resume()
                }
            }

            ACTION_FLAG_MOMENT -> {
                val at = recordingClock.audioElapsedMs()
                if (at == null) {
                    AppLogger.w(TAG, "Flag pressed with no recording running; ignoring.")
                } else {
                    PendingFlags.add(at)
                    // Re-post so the button's own label shows the new count. A button that appears
                    // to do nothing gets pressed again, which is how one moment becomes five marks.
                    updateNotification()
                    // The toast as well, for the case where the shade is already closed. It is not
                    // relied on: with the shade open it renders behind it and is never seen, which
                    // is exactly what was reported.
                    notificationHelper.showFlagToast(PendingFlags.count())
                    AppLogger.i(TAG, "Marked ${at}ms into the recording (${PendingFlags.count()} so far).")
                }
            }

            ACTION_STOP_RECORDING -> {
                // Mark stop FIRST so an in-flight start (blocked in the daemon cold-start) aborts instead
                // of turning the mic on after the call has ended.
                stopRequested = true
                serials.onStop()
                stopRecordingSessionAndService()
            }
            ACTION_NOTIFICATION_DISMISSED -> {
                AppLogger.d(TAG, "Ongoing foreground service notification dismissed by user (Android 14+), reposting.")
                updateNotification()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Posts the notification a foreground start must show straight away. It describes the state this command
     * is about to enter, not the one the service is in: a freshly started service is in Standby, and posting
     * that first flashed "Press to start recording" on every automatically recorded call (issue #31). See
     * [RecordingNoticePolicy].
     *
     * @return whether the VoIP recorder already has this call, for the start that follows.
     */
    /** #375: the quiet standby this command enters, posted as the opening notice; null for every other command. */
    private fun standbyFor(action: String?, meta: RecordingMetadata?, quiet: Boolean): RecordingServiceState? =
        if (quiet && action == ACTION_STANDBY) RecordingServiceState.Standby(meta, quiet = true) else null

    private fun postOpeningNotice(
        action: String?,
        currentMeta: RecordingMetadata?,
        quietStandby: Boolean = false,
    ): RecordingPolicy.AppCallAtStart {
        val isStartRequest = action == ACTION_START_RECORDING || action == ACTION_MANUAL_START
        val (appCall, appCallLine) = if (isStartRequest) appCallAtStart() else RecordingPolicy.AppCallAtStart.CARRIER to null
        // A hand-off posts the same benign placeholder as a stand-down: this service records nothing for an app call either way.
        val voipCall = appCall != RecordingPolicy.AppCallAtStart.CARRIER
        noticeSharing = StatusNoticeSharing.next(applicationContext, isStartRequest, voipCall, noticeSharing, ::logOffMain)
        val opening = RecordingNoticePolicy.opening(
            isStartRequest = isStartRequest,
            hasSession = hasSession || isCurrentlyRecording,
            hasMetadata = currentMeta != null,
            isVoipCall = voipCall,
        )
        val notification = if (opening == RecordingNoticePolicy.Opening.STAND_DOWN) {
            // The VoIP recorder owns this call; this carrier service is about to stop (see the
            // voipCall branch in onStartCommand). Post the benign placeholder, never the actionable
            // Standby — otherwise its Record button lingers beside the VoIP recording all call (#54).
            notificationHelper.getStandingAsideNotification()
        } else {
            val openingState = currentMeta
                ?.takeIf { opening == RecordingNoticePolicy.Opening.PREPARING }
                ?.let { RecordingServiceState.Starting(it) }
                // #375: a quiet standby is quiet from its first post, or the heads-up has already happened.
                ?: standbyFor(action, currentMeta, quietStandby)
                ?: currentState
            notificationHelper.getNotification(openingState, SimNotice.label)
        }
        startForegroundWithType(notification)
        appCallLine?.let(::logOffMain)
        return appCall
    }

    override fun onDestroy() {
        // Always clean up, even if the OS kills the service mid-recording.
        // This is the guaranteed last callback before the service process is cleaned up.
        AppLogger.v(TAG, "RecordingForegroundService is destroying... Ensuring cleanup...")
        stopRequested = true
        serials.onStop()
        serviceScope.cancel()
        // The service ends with its call: its end notice, if any, has been posted by now (W3-G12 §4.1).
        CallKeys.end(NoticeRoute.PHONE)
        // Inline: the process may be taken right after this callback, so the recorder is stopped here and not on the worker.
        stopRecordingSessionAndService(inline = true)
        // After the stop path: the watch's thread goes and is never made again (G16 §5.2).
        spaceWatch?.shutdown()
        SharedStatusNotice.setLive(SharedStatusNotice.Owner.CARRIER, SharedStatusNotice.Live.NONE)
        super.onDestroy()
    }

    // ── Service internal logic ───────────────────────────────────────
    /**
     * Orchestrates the recording state at the Service level.
     * Creates a new [AudioRecordingEngine], starts the I/O pipeline, updates the visible notification,
     * and handles fatal [PipelineInitializationException].
     */
    private fun awaitLastCaptureStopped() {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val wait = callFinishQueue.awaitCaptureStopped(CAPTURE_STOPPED_WAIT_MS)
        if (wait == CallFinishQueue.Wait.NOTHING_PENDING) return
        CallEndLog.record(
            applicationContext,
            SafeLine.of(CallLines.FGS_START_WAITED_FOR_STOP, Arg.ms(android.os.SystemClock.elapsedRealtime() - t0), Arg.flag(wait == CallFinishQueue.Wait.WAITED)),
        )
    }

    private fun startNewRecordingSession(metadata: RecordingMetadata, budget: com.baba.callvault.server.CallStartBudget) {
        if (hasSession) {
            AppLogger.w(TAG, "startNewRecordingSession() called while already active – ignoring")
            return
        }

        awaitLastCaptureStopped()
        // A capture starts: nothing an earlier one measured may judge this call (review N28), and a late encoder of the
        // last call must not keep driving this call's hold and Microphone-access probes (BabApps #432, N2-066).
        com.baba.callvault.server.LiveCaptureZeroRun.begin()
        // Whether the answer wait started this capture on an ACTIVE read: the call had connected when it began. Snapshotted
        // here, never asked of the live setting at the end of the call (N2-100).
        startedAtAnswerThisCall = metadata.startedAtAnswer
        captureRestartedMidCall = false
        // 1. Create a new session (declared here to allow cleanup if startPipeline fails)
        val activeSession = newEngine()
        daemonLossNotified = false
        handoffEnded = false
        captureNeverStartedNotified = false
        captureStartedWallMs = 0L // a failed attempt must not name the previous call's time
        callRoute = CallAudioRoute.UNKNOWN
        // A fresh timeline and a fresh mark buffer for this call. beginCall() also drops anything a
        // previous call left behind after ending badly, so marks can never spill onto the next one.
        recordingClock.start()
        PendingFlags.beginCall()
        switchedToMix = false
        shippedOptOutTold = false
        lastRouteObservation = null
        inCallSeenThisCall = false
        wifiProof = newWifiProof()

        try {
            // 2. Try to start the pipeline. Pass our stop flag so the (slow, daemon-cold-start) start
            //    aborts before touching the daemon if the call already ended — preventing a mic that
            //    turns on after the call with nothing to stop it.
            val wanted = runCatching {
                routeDecision("start", engineCanSwitch = true, msSinceCaptureStart = 0, note = ::noteStartDecision).route
            }.onFailure { AppLogger.w(WifiCallRoute.TAG, "route check at start failed: ${it.message}") }
                .getOrDefault(WifiCallRoute.Route.CALL_SOURCE)
            // r5 H4: this start-time choice is 2.5.1's shipped Samsung route (the app-call mix with its microphone), unchanged by #393; with the new route in the build it is said in the report.
            if (wanted == WifiCallRoute.Route.APP_CALL_MIX && com.baba.callvault.services.recording.callswitch.CallSwitchEnable.isOn()) {
                CallEndLog.decision(
                    applicationContext,
                    com.baba.callvault.services.recording.callswitch.CallSwitchLog.micPath(
                        com.baba.callvault.services.recording.callswitch.CallSwitchLog.MicPath.SHIPPED_ROW, com.baba.callvault.services.recording.callswitch.RouteReason.SHIPPED_AT_START,
                    ),
                )
            }
            // The budget, not the resettable flag: a STOP after this start began ends it even if a later START cleared
            // stopRequested (N2-017). It reads no call state.
            val started = activeSession.startPipeline(this, metadata, budget::ended, wanted, carrierWait = carrierWaitFor(budget))
            if (!serials.isCurrent(budget.serial)) {
                // R3-M1: the pipeline started after a STOP and a newer START: this capture is the old call's, begun after
                // it ended. Its own resources go; nothing shared (the state, the notice, the service) is touched.
                CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_START_DISCARD_NEWER_AFTER, CallWords.serial(budget.serial)))
                activeSession.cancel(this)
                activeSession.abandonClaim()
                return
            }
            if (started == WifiCallRoute.Route.APP_CALL_MIX) {
                switchedToMix = true
                isAppMixSession = true
            } else if (wanted == WifiCallRoute.Route.APP_CALL_MIX) {
                switchedToMix = true // tried once; no loops
                notificationHelper.showErrorNotice(R.string.wifi_call_switch_failed, NoticeRoute.PHONE)
            }
            // 3. Success
            captureStartedAt = android.os.SystemClock.elapsedRealtime()
            captureStartedWallMs = System.currentTimeMillis()
            noteCallRoute()
            // The cached idle reading now; a fresh one is asked for off this thread so the start is never held up. Either
            // can name the cause at the call's end (a toggle read that lands after the start still counts there).
            val serial = callSerial.incrementAndGet()
            val startedWallMs = captureStartedWallMs
            callEvidence.set(CallEvidence(serial = serial, uptimeAtStartMs = android.os.SystemClock.elapsedRealtime()))
            serviceScope.launch(Dispatchers.IO) { gatherCallEvidence(serial, startedWallMs) }
            val becameActive = synchronized(startLock) {
                serials.isCurrent(budget.serial).also { current ->
                    if (current) currentState = RecordingServiceState.Active(activeSession, false, metadata)
                }
            }
            if (!becameActive) {
                // General L2: a newer start was accepted just before this one became Active. Its own capture goes; nothing shared.
                CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_START_DISCARD_NEWER_BEFORE, CallWords.serial(budget.serial)))
                activeSession.cancel(this)
                activeSession.abandonClaim()
                return
            }
            // W3-G06 §2.9: a FAST bring-up's deferred work, on this service's scope, tied to this call's budget (Kotlin M1, M2).
            if (activeSession.consumePostStartWorkDue() && PostStartWork.claim(applicationContext)) {
                serviceScope.launch(Dispatchers.IO) { PostStartWork.run(applicationContext, budget::ended) }
                    .invokeOnCompletion { PostStartWork.release() }
            }
            AppLogger.i(TAG, "Recording pipeline started successfully")
            FreeSpaceMonitor.checkAsync(applicationContext, logLine = true)
            // Its own thread, first tick at once: nothing here waits on it (G16 §5.2).
            spaceWatch?.start(serial)
            val capturePathLine: SafeLine = CallEndLog.capturePath(
                activeSession.capturePathName(),
                runCatching { AppPreferences(applicationContext).getPrivilegedMode().name }.getOrDefault("?"),
                runCatching { AppPreferences(applicationContext).getAudioSource() }.getOrDefault("?"),
                runCatching { AppPreferences(applicationContext).getAudioCodec() }.getOrDefault("?"),
            )
            CallEndLog.record(applicationContext, capturePathLine)
            // G09-A N3: a stored codec or source this version does not know is recorded with the default; say so (flags only).
            runCatching {
                val stored = AppPreferences(applicationContext)
                val sourceUnknown = AudioSettingResolver.source(stored.getAudioSource(), android.os.Build.VERSION.SDK_INT).kind == AudioSettingResolver.Kind.UNKNOWN
                val codecUnknown = AudioSettingResolver.codec(stored.getAudioCodec()).kind == AudioSettingResolver.Kind.UNKNOWN
                if (sourceUnknown || codecUnknown) {
                    CallEndLog.record(applicationContext, SafeLine.of(CallEndLines.CAPTURE_SETTING_UNKNOWN, Arg.flag(sourceUnknown), Arg.flag(codecUnknown)))
                }
            }
            serviceScope.launch { startRouteWatch() }
            // Belt-and-suspenders: if a STOP landed in the tiny window after the daemon accepted the
            // recording but before we reached here, tear it down immediately so capture (and the mic)
            // does not linger past the call.
            if (stopRequested || budget.ended()) {
                AppLogger.w(TAG, "Stop requested during startup; tearing down the just-started session")
                stopRecordingSessionAndService()
            }
        } catch (e: PipelineInitializationException) {
            if (e is OrphanSessionKeptException) {
                // Not a failure: the recorder is recording this call already, for the CallVault process the phone
                // killed mid-call (Q25). It is stopped and saved under its own name when the call ends (C2).
                AppLogger.i(TAG, "Not starting a second recording: ${e.message}")
            } else {
                AppLogger.e(TAG, e.message ?: "", e.cause ?: e)
                // The same facts as the generic catch of ACTION_START (BabApps #701): most failed starts end here, and said nothing with logging off.
                CallEndLog.decision(applicationContext, CallEndLog.startFailed(e.cause ?: e, RecorderConnection.isConnected, com.baba.callvault.integrations.adb.AdbShell.adbdState().toString()))
                if (budget.endedByNewCall()) {
                    // R2-L1: a STANDBY for the next call ended this waiting start. Its "not recorded" notice is still due (Q25): it
                    // is a separate error notice, so it cannot touch the new call's Record notice. Nothing else of the old start's
                    // shared clean-up runs. No capture of any kind follows: both sides or nothing.
                    // R3-M1: the notice first; the line then says what happened.
                    val shown = runCatching { notificationHelper.showErrorNotice(e.noticeRes, NoticeRoute.PHONE) }.isSuccess
                    val standbyLine: SafeLine = SafeLine.of(
                        if (shown) CallLines.FGS_START_ENDED_BY_STANDBY_SHOWN else CallLines.FGS_START_ENDED_BY_STANDBY_NOT_POSTED,
                        CallWords.serial(budget.serial),
                    )
                    CallEndLog.record(applicationContext, standbyLine)
                    testEvents?.invoke(TEST_EVENT_ENDED_NOTICE)
                } else {
                    ifStillCurrent(budget.serial, StartStep.ERROR_NOTICE) { notificationHelper.showErrorNotice(e.noticeRes, NoticeRoute.PHONE) }
                }
            }
            // Ensure partial resources are cleaned up: this start's own engine, always (R3-M1).
            activeSession.cancel(this)
            ifStillCurrent(budget.serial, StartStep.STANDBY_AND_STOP) {
                currentState = RecordingServiceState.Standby(metadata)
                stopRecordingSessionAndService()
            }
        } catch (e: Throwable) {
            // Anything else (a cancelled start, a bug) drops this engine without its release: its recorder claim must
            // not outlive it, or the recorder reads as ours for good and a real orphan is never stopped (C2 item 8).
            activeSession.abandonClaim()
            throw e
        }
    }

    /** A recording engine with the service's failure callbacks attached. */
    private fun newEngine(): AudioRecordingEngine = AudioRecordingEngine().apply {
        // Surface a mid-call daemon death immediately — the pipeline "started successfully" only
        // proves the dispatch worked, and a daemon that dies right after leaves an empty file.
        onDaemonLostDuringRecording = {
            daemonLossNotified = true
            // The recorder died: nothing is being recorded, whatever the engine state still says (UI-1).
            SharedStatusNotice.setLive(SharedStatusNotice.Owner.CARRIER, SharedStatusNotice.Live.NONE)
            notificationHelper.showErrorNotice(R.string.recording_error_daemon_died, NoticeRoute.PHONE)
        }
        // Resilient recording that ended early mid-call (review C33): the call may still be up and nothing more is being
        // recorded. Counted like the recorder dying, so the short file is not judged Verified, and said at once.
        onHandoffCaptureEnded = {
            handoffEnded = true
            daemonLossNotified = true
            SharedStatusNotice.setLive(SharedStatusNotice.Owner.CARRIER, SharedStatusNotice.Live.NONE)
            notificationHelper.showErrorNotice(R.string.recording_error_handoff_ended, NoticeRoute.PHONE)
        }
        // A live daemon that never started a capture — typically a codec or bit rate the device
        // refuses. Not routed through daemonLossNotified, because the daemon is alive and the two
        // messages say different things.
        onCaptureNeverStarted = {
            captureNeverStartedNotified = true
            SharedStatusNotice.setLive(SharedStatusNotice.Owner.CARRIER, SharedStatusNotice.Live.NONE)
            val storageFull = FreeSpacePolicy.startFailureIsStorageFull(
                freeNowBytes = FreeSpaceMonitor.freeBytes(applicationContext),
                folderOnPhoneStorage = FreeSpaceMonitor.folderOnPhoneStorage(applicationContext),
            )
            val message = if (storageFull) R.string.storage_full_empty_text else R.string.recording_error_capture_never_started
            notificationHelper.showErrorNotice(message, NoticeRoute.PHONE)
        }
    }

    // ── Wi-Fi call route (#45) ─────────────────────────────────────────────────────

    /**
     * The evidence a verdict may need, gathered off the main thread while the call runs and only for this call's [serial]:
     * the Microphone access toggle (read now, at the start and again a few seconds in), whether this is the first call since
     * boot, who else is recording (once, a few seconds in, after our own capture has registered), and once a second whether the
     * mic is muted (every few seconds whether the call is on hold), so a quiet stretch the user or the other side caused is
     * never called a lost capture. Every step is bounded and a failure leaves that piece unknown, and says so in the log.
     */
    private suspend fun gatherCallEvidence(serial: Long, startedWallMs: Long) {
        fun publish(change: (CallEvidence) -> CallEvidence) { callEvidence.updateAndGet { if (it.serial == serial) change(it) else it } }
        val audio = applicationContext.getSystemService(android.media.AudioManager::class.java)
        var lastCallStateLine: String? = null
        // The two live zero runs come in ONE binder transaction, and a second ask within the same tick reuses it.
        var runsAt = 0L
        var runsCache = LiveCaptureZeroRun.NONE to LiveCaptureZeroRun.NONE
        fun runs(): Pair<Long, Long> {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - runsAt > RUNS_REUSE_MS) { runsCache = LiveZeroRunSource.readBoth(); runsAt = now }
            return runsCache
        }
        // Microphone access is read at the start, six seconds in, and whenever a capture channel goes to exact zeros for two
        // seconds (BabApps #432): every BLOCKED reading is kept with its time, so a mid-call switch-off is not missed.
        // The learned channel map is read here, on IO, at the start of the call (two small prefs reads), so the stop path never does.
        resolveNearChannel()?.let { (near, source) -> publish { it.copy(nearChannel = near, nearSource = source) } }
        val sampler = CallGuardSampler(
            readZeroRunMs = { runs().first },
            isMuted = { audio?.isMicrophoneMute == true },
            readHold = {
                // The raw call-state text, once and again whenever it changes: the next device run then holds the real format.
                CallHoldProbe.isHeld { raw ->
                    val line = CallHoldProbe.zeroRunReadLine(raw)
                    val rendered = line.render()
                    if (rendered != lastCallStateLine) {
                        lastCallStateLine = rendered
                        CallEndLog.record(applicationContext, line)
                    }
                }
            },
            nowMs = android.os.SystemClock::elapsedRealtime,
            readAnyZeroRunMs = { runs().second },
            // An unreadable dump is NO reading (null), never "allowed".
            readMicBlocked = { MicPrivacy.readNow(applicationContext, "a capture channel went to zeros").blockedOrNull() },
        )
        fun readMic(why: String) {
            val reading = MicPrivacy.readNow(applicationContext, why).blockedOrNull() ?: return // unreadable = no reading
            if (reading) {
                sampler.noteMicBlocked(android.os.SystemClock.elapsedRealtime())
                publish { it.copy(micBlocked = true, guard = sampler.seen) }
            } else {
                sampler.noteMicAllowed(android.os.SystemClock.elapsedRealtime())
                publish { it.copy(guard = sampler.seen) }
            }
        }
        readMic("call start")
        val first = runCatching { BootCallMarker.noteCall(applicationContext) }.getOrNull()
        publish { it.copy(firstCallSinceBoot = first) }
        var second = 0
        var lastSeen = CallGuardSampler.Seen()
        while (callSerial.get() == serial && currentState is RecordingServiceState.Active && !stopRequested) {
            val seen = sampler.tick()
            com.baba.callvault.services.recording.handoff.TakeoverCallState.note(seen, android.os.SystemClock.elapsedRealtime()) // #400: no new read, the gate uses this tick
            if (seen != lastSeen) {
                if (seen.zeroRunUnsupported && !lastSeen.zeroRunUnsupported) {
                    CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_ZERO_RUN_UNREADABLE))
                }
                if (seen.micBlockedAtMs.size > lastSeen.micBlockedAtMs.size) publish { it.copy(micBlocked = true) }
                if (seen.micReadsGaveUp && !lastSeen.micReadsGaveUp) {
                    CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_MIC_READS_GAVE_UP, Arg.count(CallGuardSampler.MAX_FAILED_READS)))
                }
                lastSeen = seen
                publish { it.copy(guard = seen) }
            }
            if (second == OTHER_RECORDERS_SAMPLE_SECOND) {
                readMic("call, 6 s in")
                val outcome = runCatching { OtherRecorders.read(applicationContext, startedWallMs, System.currentTimeMillis()) }
                    .getOrElse { OtherRecorders.Outcome.Failed(it::class) }
                OtherRecorders.record(applicationContext, outcome)
                publish { it.copy(otherRecorders = (outcome as? OtherRecorders.Outcome.Read)?.packages) }
            }
            delay(1_000L)
            second++
        }
    }

    /** Folds the route the call audio has right now into [callRoute]; reads only the audio service, no disk. */
    private fun noteCallRoute() {
        callRoute = CallAudioRoute.strongest(callRoute, CallAudioRoute.read(applicationContext))
    }

    /** Decides the route from a live snapshot and logs it when it or what it saw changed. */
    private fun routeDecision(
        where: String,
        engineCanSwitch: Boolean,
        msSinceCaptureStart: Long,
        wifiProven: (() -> Boolean)? = null,
        note: (WifiCallRoute.Decision, WifiCallRoute.Inputs) -> Unit = { _, _ -> },
    ): WifiCallRoute.Decision {
        val (raw, seen) = WifiCallRoute.snapshot(this, switchedToMix, appPreferences.isVoipRecordingEnabled(), msSinceCaptureStart)
        if (raw.mode == android.media.AudioManager.MODE_IN_CALL) inCallSeenThisCall = true
        val inputs = raw.copy(
            daemonConnected = raw.daemonConnected && engineCanSwitch,
            inCallSeenFirst = inCallSeenThisCall,
            armWanted = runCatching { LoopbackArmPolicy.read(this).wanted }.getOrDefault(false), // #695: the proof path's term only; 2.5.1's keep the setting
            bothSidesSetting = appPreferences.isWifiBothSidesEnabled(),
        )
        val decision = WifiCallRoute.decide(inputs, wifiProven).also { note(it, inputs) }
        val observation = WifiCallRoute.Observation(decision, seen)
        if (WifiCallRoute.isWorthLogging(lastRouteObservation, observation)) {
            AppLogger.i(WifiCallRoute.TAG, "route[$where] ${decision.route} (${decision.reason}) $seen")
            if (decision.reason == WifiCallRoute.Reason.NOT_SAMSUNG) {
                AppLogger.i(WifiCallRoute.TAG, "Would have switched to the app-call capture, but this is not a Samsung; decision only")
            }
            if (decision.reason == WifiCallRoute.Reason.APP_CALLS_OFF) {
                AppLogger.i(WifiCallRoute.TAG, "This looks like a Wi-Fi call; app-call recording is off and Telecom has not proven a Wi-Fi call (or the loopback policy is not wanted), so it stays one-sided")
            }
        }
        lastRouteObservation = observation
        return decision
    }

    /** The start check's always-on line, off this thread: the capture start never waits for a log write, and a quick stop never loses it (as [logOffMain]). */
    private fun noteStartDecision(d: WifiCallRoute.Decision, i: WifiCallRoute.Inputs) {
        serviceScope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) { wifiProof.noteStart(d, i) }
    }

    /** The ports of one carrier call's route: real settings, the real recorder connection, the call's token. Split from the loop so a test can drive a switch through it. */
    internal fun carrierPorts(
        active: RecordingServiceState.Active,
        sink: ((SafeLine) -> Unit)? = null,
        notice: ((Int) -> Unit)? = null,
        seams: com.baba.callvault.services.recording.callswitch.RouteSeams? = null,
        seqStart: Int = routePorts?.lastSeq ?: 0,
    ): com.baba.callvault.services.recording.callswitch.CarrierRoutePorts =
        com.baba.callvault.services.recording.callswitch.CarrierRoutePorts(
            app = applicationContext,
            seqStart = seqStart,
            voipSettingOn = { appPreferences.isVoipRecordingEnabled() },
            engineCanSwitch = { !active.engine.isLocalFallback },
            // The open handoff's token, else this call's direct token, read live from THIS call's engine: 0 once it is released, so a switch never carries another call's token.
            callToken = { active.engine.routeCallToken },
            showNotice = notice ?: { res -> serviceScope.launch { notificationHelper.showErrorNotice(res, NoticeRoute.PHONE) }; Unit },
            bothSidesOn = { appPreferences.isWifiBothSidesEnabled() },
            sink = sink ?: { line -> com.baba.callvault.services.recording.callswitch.CallSwitchLog.write(applicationContext, line) },
            clock = seams?.clock ?: android.os.SystemClock::elapsedRealtime,
            // The user's channel from the learned map or the override (blocking prefs read: the route thread only); null = unknown, and then nothing is switched.
            nearChannel = { resolveNearChannel()?.first },
            isHandoffCall = { active.engine.isHandoffCall },
            endSegment = seams?.endSegment ?: { source -> com.baba.callvault.services.recording.handoff.HandoffReceiver.requestSegmentEnd(active.engine.handoffSessionId, source) },
            pause = seams?.pause ?: { ms -> Thread.sleep(ms) },
            publishSpans = { spans -> com.baba.callvault.data.health.CapturedSources.publish(active.engine.captureSessionId, spans) },
        )

    /** One carrier call's route, wired: its ports, its orchestrator, the engine's gate listener and the call's end. [finish] is told the recorder's `composite_trace` dump (null when unreadable). */
    internal class CarrierRoute(
        val ports: com.baba.callvault.services.recording.callswitch.CarrierRoutePorts,
        val orchestrator: com.baba.callvault.services.recording.callswitch.RouteOrchestrator,
        val finish: (String?) -> Unit,
        /** The call is over: a tick still in flight tells and changes nothing (r5 M2). */
        val end: () -> Unit = {},
    )

    /**
     * Wires one carrier call's route (G02-D3 r4): every both-sides gate verdict of a takeover reaches the route through the engine's listener, the summary line names the last one, and a
     * far-only fail after a swap sends the call back to VOICE_CALL's far ([poke] wakes the route to act on it at once).
     */
    internal fun carrierRoute(
        active: RecordingServiceState.Active,
        sink: ((SafeLine) -> Unit)? = null,
        notice: ((Int) -> Unit)? = null,
        seams: com.baba.callvault.services.recording.callswitch.RouteSeams? = null,
        poke: () -> Unit = { routeLoop?.poke() },
    ): CarrierRoute {
        val ports = carrierPorts(active, sink, notice, seams)
        val orchestrator = com.baba.callvault.services.recording.callswitch.RouteOrchestrator(ports)
        active.engine.routeGateListener = { verdict, farOnly ->
            ports.noteGate(verdict)
            if (farOnly && verdict is com.baba.callvault.services.recording.handoff.GateVerdict.Fail) { orchestrator.noteForwardGateFailed(); poke() }
        }
        val finish: (String?) -> Unit = { dump ->
            val lines = com.baba.callvault.services.recording.callswitch.CompositeTraceLines.parse(dump)
            val maxOffset = com.baba.callvault.services.recording.callswitch.CompositeTraceLines.maxOffsetMs(dump)
            orchestrator.finish(lines, maxOffset)
        }
        return CarrierRoute(ports, orchestrator, finish, end = orchestrator::markEnded)
    }

    /**
     * Starts `cv-route` for this carrier call when the build's gate is on. A route that is already running is ended first, its records finished (r5 M6): a second start never leaves the first
     * one's summary unwritten, and the new route continues the request numbers so the recorder does not refuse them as stale.
     */
    private fun startCarrierRouteLoop() {
        val previousLoop = routeLoop
        previousLoop?.stop(); routeLoop = null
        routeEnd?.invoke(); routeEnd = null
        routeFinish?.let { previous ->
            routeFinish = null
            serviceScope.launch(Dispatchers.IO) { previousLoop?.awaitStopped(ROUTE_STOP_WAIT_MS); com.baba.callvault.utils.runCatchingSuspend { previous(null) } }
        }
        if (!com.baba.callvault.services.recording.callswitch.CallSwitchEnable.isOn()) return
        val active = currentState as? RecordingServiceState.Active ?: return
        val route = carrierRoute(active)
        routeFinish = route.finish
        routeEnd = route.end
        routePorts = route.ports
        routeLoop = com.baba.callvault.services.recording.callswitch.RouteLoop(
            // The shipped Samsung route (2.5.1's runSwitch) is stepped on this same thread after the new route's own tick (r5 H4).
            tick = { route.orchestrator.tick(); shippedRouteStep(active) },
            onTickFailed = { t -> AppLogger.w(WifiCallRoute.TAG, "route tick failed: ${t.javaClass.simpleName}") },
        ).also { it.start() }
    }

    /**
     * G02-D3 r5 H4 (coordinator decision 2026-12-04): until K3 exists, a call where 2.5.1's Samsung WIFI_CALL route applies AND the new route cannot act (no learned channel, no runs, an old or refusing recorder, or VOICE_CALL gives no side at all) runs EXACTLY 2.5.1's route, [runSwitch], switch ON or OFF; the new route then stands down. Everything else is the new route's. Runs on `cv-route`. True when the shipped route was started.
     */
    internal fun shippedRouteStep(
        active: RecordingServiceState.Active,
        readRuns: () -> LongArray = { LiveZeroRunSource.readSix(0) },
        launch: (WifiCallRoute.Reason, com.baba.callvault.services.recording.callswitch.RouteReason) -> Unit = ::startShippedSwitch,
        lastRead: () -> com.baba.callvault.services.recording.callswitch.RouteInputs? = { routePorts?.lastRead() },
        wifiProven: () -> Boolean = { wifiProof.proven() },
        mixCheck: () -> com.baba.callvault.server.SwitchCode? = { routePorts?.lastCheckCode },
        inCommunication: () -> Boolean = { getSystemService(android.media.AudioManager::class.java)?.mode == android.media.AudioManager.MODE_IN_COMMUNICATION },
    ): Boolean {
        if (stopRequested || isShuttingDown || switchedToMix) return false
        val sinceStart = android.os.SystemClock.elapsedRealtime() - captureStartedAt
        val proof = wifiProof
        val isSamsung = { android.os.Build.MANUFACTURER.equals("samsung", ignoreCase = true) }
        proof.logLate(sinceStart, isSamsung, inCommunication) { VoipTelephonyGate.managedCallInProgress(this) } // log only, past the window: never a switch (#695)
        proof.logOnce(sinceStart, isSamsung, inCommunication) // the call's transport line, once; read only where it can matter (#695)
        if (sinceStart > com.baba.callvault.services.recording.callswitch.SwitchThresholds.SHIPPED_MIC_WINDOW_MS) return false // 2.5.1's window: after it the shipped route never switched
        val decision = routeDecision("change", engineCanSwitch = !active.engine.isLocalFallback, msSinceCaptureStart = sinceStart, wifiProven = wifiProven.takeIf { appPreferences.isWifiBothSidesEnabled() }, note = proof::noteDecision)
        if (decision.route != WifiCallRoute.Route.APP_CALL_MIX) return false
        val inputs = lastRead()
        if (inputs?.mix == com.baba.callvault.services.recording.callswitch.MixAnswer.USER_OFF || (inputs == null && !appPreferences.isWifiBothSidesEnabled())) {
            // Opted out of "record Wi-Fi calls with both sides" (read from the setting when no route read exists yet): no app-call mix, no microphone, said once.
            if (!shippedOptOutTold) {
                shippedOptOutTold = true
                CallEndLog.decision(applicationContext, com.baba.callvault.services.recording.callswitch.CallSwitchLog.micPath(com.baba.callvault.services.recording.callswitch.CallSwitchLog.MicPath.REFUSED_TERM, com.baba.callvault.services.recording.callswitch.RouteReason.USER_OFF))
            }
            return false
        }
        // #695: a call switched on the Wi-Fi proof opens the mix only on the recorder's own READY this tick; then the gate says whether the new route could act on it.
        if (decision.reason == WifiCallRoute.Reason.WIFI_CALL_PROVEN && !proof.mixReady(runCatching(mixCheck).getOrNull())) return false
        val gate = com.baba.callvault.services.recording.callswitch.ShippedRouteGate
        val runs = runCatching(readRuns).getOrDefault(LongArray(0))
        val proven = decision.reason == WifiCallRoute.Reason.WIFI_CALL_PROVEN
        val why = (if (proven) gate.provenReason(inputs, runs) else gate.standDownReason(inputs, runs)) ?: return false.also { if (proven) proof.noteLeftToOther(inputs) }
        if (stopRequested || isShuttingDown) return false // the reads above take time: a call that ended during them is not switched (BabApps #701)
        launch(decision.reason, why)
        return true
    }

    internal fun routeDecisionForTest() = routeDecision("test", engineCanSwitch = true, msSinceCaptureStart = 0)
    internal fun setCaptureStartedAtForTest(elapsedMs: Long) { captureStartedAt = elapsedMs }

    /** Starts 2.5.1's mid-call switch once, stands the new route down and logs the path (the always-on line says SHIPPED_ROW). */
    private fun startShippedSwitch(reason: WifiCallRoute.Reason, why: com.baba.callvault.services.recording.callswitch.RouteReason) {
        synchronized(switchLock) {
            if (switchInProgress || switchedToMix) return
            switchedToMix = true
            switchInProgress = true
        }
        CallEndLog.decision(
            applicationContext,
            com.baba.callvault.services.recording.callswitch.CallSwitchLog.micPath(
                com.baba.callvault.services.recording.callswitch.CallSwitchLog.MicPath.SHIPPED_ROW, why,
            ),
        )
        routeLoop?.stop(); routeEnd?.invoke()
        serviceScope.launch(Dispatchers.IO) { switchToAppCallMix(reason) }
    }

    private fun startRouteWatch() {
        if (isShuttingDown || currentState !is RecordingServiceState.Active) return
        routeWatcher?.stop()
        startCarrierRouteLoop()
        routeWatcher = WifiCallRouteWatcher(this) {
            try {
                onRouteEvent()
            } catch (t: Throwable) {
                AppLogger.w(WifiCallRoute.TAG, "route check failed: ${t.message}")
            }
        }.also { it.start() }
    }

    /** Main thread. Starts the one-way switch when the call turns out to be a Wi-Fi call. */
    private fun onRouteEvent() {
        val active = currentState as? RecordingServiceState.Active ?: return
        noteCallRoute()
        if (stopRequested || isShuttingDown) return
        // THE RULE (G02-D3 r2): with the enable gate ON the new orchestration owns the call and runSwitch is never started; with it OFF everything below
        // is 2.5.1's shipped Samsung route, unchanged. The two never run in one build.
        if (com.baba.callvault.services.recording.callswitch.CallSwitchEnable.isOn()) { routeLoop?.poke(); return }
        val sinceStart = android.os.SystemClock.elapsedRealtime() - captureStartedAt
        val decision = routeDecision(
            "change", engineCanSwitch = !active.engine.isLocalFallback, msSinceCaptureStart = sinceStart
        )
        if (decision.reason == WifiCallRoute.Reason.WINDOW_PASSED) {
            // Never switches after the window, so stop watching.
            routeWatcher?.stop()
            routeWatcher = null
            return
        }
        if (decision.route != WifiCallRoute.Route.APP_CALL_MIX) return
        synchronized(switchLock) {
            if (switchInProgress || switchedToMix) return
            switchedToMix = true
            switchInProgress = true
        }
        serviceScope.launch(Dispatchers.IO) { switchToAppCallMix(decision.reason) }
    }

    /**
     * Replaces the carrier capture with the app-call capture, mid-call, once.
     *
     * The first capture is fully closed and its file discarded BEFORE the mix and mic open: two voice
     * captures at once silently drop the user's own side. If the mix cannot start, the carrier capture
     * is started again once. Nothing thrown here may escape: this runs mid-call on a scope with no
     * handler, and a crash would lose the call.
     */
    private fun switchToAppCallMix(reason: WifiCallRoute.Reason) {
        val trail = MixSwitchTrail(reason)
        try {
            runSwitch(trail)
        } catch (e: Throwable) {
            trail.exit = MixSwitchTrail.Exit.THREW; trail.failure = e
            // Throwable, not Exception: an Error from native handoff code must not crash the app mid-call.
            AppLogger.e(WifiCallRoute.TAG, "switch failed unexpectedly: ${e.message}", e)
            notificationHelper.showErrorNotice(R.string.wifi_call_switch_aborted, NoticeRoute.PHONE)
            // An Active state still holding the old engine is fine: release() is idempotent and
            // publishes whatever it kept at the end of the call.
        } finally {
            runCatching { CallEndLog.decision(applicationContext, trail.line(callEndingNow = stopRequested || stopDuringSwitch)) }
            val stopNow = synchronized(switchLock) {
                switchInProgress = false
                stopDuringSwitch.also { stopDuringSwitch = false }
            }
            // Directly, not through serviceScope: onDestroy may already have cancelled it, and a
            // stop that never runs would leave the new capture (and the mic) on.
            if (stopNow || stopRequested) stopRecordingSessionAndService()
        }
    }

    private fun runSwitch(trail: MixSwitchTrail) {
        val active = currentState as? RecordingServiceState.Active
        if (active == null || stopRequested) {
            trail.exit = MixSwitchTrail.Exit.CALL_ENDING
            return
        }
        // The window bounds what a switch can discard, including when a STOP lands between this
        // check and the release (the call then keeps nothing of those seconds). Re-checked here in
        // case the queue was slow.
        val sinceStart = android.os.SystemClock.elapsedRealtime() - captureStartedAt
        if (sinceStart > WifiCallRoute.SWITCH_WINDOW_MS + SWITCH_QUEUE_GRACE_MS) {
            trail.exit = MixSwitchTrail.Exit.PAST_WINDOW
            return
        }
        val old = active.engine
        trail.from = when {
            old.handoffRecording -> MixSwitchTrail.From.HANDOFF
            old.daemonRecording -> MixSwitchTrail.From.DAEMON
            else -> MixSwitchTrail.From.LOCAL
        }
        val discardedMs = recordingClock.audioElapsedMs()
        if (!old.release(discard = true)) {
            // Possibly still live: opening the mix and mic now would make two voice captures. The
            // old engine stays the session untouched; the call-end stop asks it to stop again and
            // finalises one file (the part before the failed stop, or the whole call if it kept going).
            trail.exit = MixSwitchTrail.Exit.FIRST_CAPTURE_KEPT
            notificationHelper.showErrorNotice(R.string.wifi_call_switch_aborted, NoticeRoute.PHONE)
            return
        }
        // Turns measured by the discarded capture must not label the new file. The clock and the
        // user's marks are left alone: marks keep their place on the call's timeline.
        CapturedSpeakerTurns.clear(old.captureSessionId)
        CapturedCaptureLevels.clear(old.captureSessionId)
        com.baba.callvault.data.health.CapturedGaps.clear(old.captureSessionId)
        trail.discardedMs = discardedMs; captureRestartedMidCall = true // whatever replaces it starts a new clock
        val startedAt = old.currentStartedAt
        var fresh = startReplacement(active.metadata, startedAt, WifiCallRoute.Route.APP_CALL_MIX, trail)
        val mix = fresh?.isAppCallMix == true
        if (fresh == null && !stopRequested) {
            fresh = startReplacement(active.metadata, startedAt, WifiCallRoute.Route.CALL_SOURCE, trail) // the carrier capture, once
        }
        trail.exit = if (mix) MixSwitchTrail.Exit.MIX_STARTED else if (fresh != null) MixSwitchTrail.Exit.CARRIER_RESTARTED else MixSwitchTrail.Exit.NOTHING_STARTED
        isAppMixSession = mix
        if (fresh == null) {
            if (!stopRequested) notificationHelper.showErrorNotice(R.string.wifi_call_switch_aborted, NoticeRoute.PHONE)
            currentState = RecordingServiceState.Standby(active.metadata)
            trail.callEnding = stopRequested || stopDuringSwitch; stopRequested = true // our own end is no hang-up (BabApps #701)
            return
        }
        if (!mix) notificationHelper.showErrorNotice(R.string.wifi_call_switch_failed, NoticeRoute.PHONE)
        currentState = RecordingServiceState.Active(fresh, false, active.metadata)
    }

    /** One start attempt for the switch; null on any failure, with its staging file removed. */
    private fun startReplacement(
        metadata: RecordingMetadata,
        startedAt: Date?,
        route: WifiCallRoute.Route,
        trail: MixSwitchTrail,
    ): AudioRecordingEngine? {
        val engine = newEngine()
        // The same call: the live start's budget (its serial and STOP baseline, R3-L2), plus the switch's own abort flag. Never waits.
        val budget = currentBudget
        return try {
            engine.startPipeline(this, metadata, { stopRequested || budget?.ended() == true }, route, startedAt)
            engine
        } catch (e: Throwable) {
            trail.failure = (e as? PipelineInitializationException)?.cause ?: e
            when (e) {
                is CancellationException -> AppLogger.i(WifiCallRoute.TAG, "replacement $route: the call ended (${e.message})")
                is PipelineInitializationException -> AppLogger.e(WifiCallRoute.TAG, "replacement $route failed: ${e.message}", e.cause ?: e)
                else -> AppLogger.e(WifiCallRoute.TAG, "replacement $route failed unexpectedly: ${e.message}", e)
            }
            runCatching { engine.release(discard = true) }
                .onFailure { AppLogger.w(WifiCallRoute.TAG, "cleanup after a failed replacement: ${it.message}") }
            // The engine may not have recorded its mode before failing, so its release can miss a
            // capture the recorder already accepted. Ask directly; both calls are idempotent.
            runCatching { RecorderConnection.service?.stopRecording() }
                .onFailure { AppLogger.w(WifiCallRoute.TAG, "stopRecording after a failed replacement: ${it.message}") }
            if (HandoffReceiver.isLive) {
                runCatching { HandoffReceiver.abort() }
                runCatching { RecorderConnection.service?.stopHandoff() }
            }
            null
        }
    }

    /**
     * Stops the current recording session and stop the foreground recording service.
     *
     * Always trigger [AudioRecordingEngine.release] so that if we are currently recording,
     * we safely shuts down the pipeline and saves the file, clears the current session,
     * removes the foreground notification, and stops the service.
     */
    private fun stopRecordingSessionAndService(inline: Boolean = false) {
        (currentState as? RecordingServiceState.Active)?.engine?.handoffSessionId?.let {
            com.baba.callvault.services.recording.handoff.HandoffReceiver.noteStopAdmission(it)
        }
        val deferred = synchronized(switchLock) {
            if (switchInProgress) stopDuringSwitch = true
            switchInProgress
        }
        if (deferred) {
            AppLogger.i(TAG, "Stop requested during a capture switch; the switch will finish it")
            return
        }
        // First, so no state change from here on re-posts the notification this is about to remove.
        // The finished recording keeps showing as it was until the notification goes.
        isShuttingDown = true
        isAppMixSession = false
        val routeLoopAtStop = routeLoop
        routeLoop?.stop()
        routeLoop = null
        routeEnd?.invoke(); routeEnd = null // a tick still in flight posts nothing after the hang-up (r5 M2)
        // The route's end runs once the capture is RELEASED (the recorder's composite has flushed and its records are complete): in the finish below. With no session to finish it runs here, off the main thread.
        val routeFinishAtStop = routeFinish
        routeFinish = null
        routeWatcher?.stop()
        routeWatcher = null
        // No low-space tick for this call from here on; the session line is written on the watch's own thread.
        spaceWatch?.stop()
        // Do not carry this call's marks into the next call.
        recordingClock.reset()
        val activeSession = (currentState as? RecordingServiceState.Active)?.engine
        activeSession?.routeGateListener = null
        if (activeSession == null) {
            routeFinishAtStop?.let { f -> serviceScope.launch(Dispatchers.IO) { routeLoopAtStop?.awaitStopped(ROUTE_STOP_WAIT_MS); f(null) } }
            if (lateFinishesPending.get() > 0) {
                // A call is still being finished off the main thread (#279): its own end stops the service, never this one.
                AppLogger.i(TAG, "No active session, but a call is still being saved; the service stays up until it is done")
                return
            }
            AppLogger.d(TAG, "No active session, exiting standby state, removing foreground notification and stopping service.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            logOffMain(StatusNoticeSharing.removedLine(noticeSharing)) // #692: the line the report lacked
            // Hands the shared notification back, so "Ready to record calls" replaces the finished call.
            SharedStatusNotice.release(SharedStatusNotice.Owner.CARRIER)
            stopSelf() // Stop the service since the session is over
            return
        }
        AppLogger.i(TAG, "Stopping active recording session, remove foreground notification and stopping service...")
        // The call's marks, taken at the stop and carried with the call (N2-007): a call that starts while this one is still saving
        // begins its own buffer and can neither take these nor lose them. Only when this stop ends a carrier session: the buffer is
        // shared with the app-call path, and a stray stop with no session must not empty a recording app call's marks.
        val marks = PendingFlags.drain()

        // Capture metadata before releasing resources, in case we need to query call logs for the final file name if phone number is empty.
        val originalMetadata = activeSession.initializationMetadata
        // Capture mimeType before release (currentCodecEnum is not cleared by release()).
        val mimeType = activeSession.currentCodecEnum.mimeType
        // And the start time, for the same reason: the rename below runs later, on another thread.
        val startedAt = activeSession.currentStartedAt
        val appCallMix = activeSession.isAppCallMix
        // What the call's end reads from this service's live per-call fields, taken NOW on the calling thread and without I/O: the
        // release below runs on the finish worker (#279), and a call that starts meanwhile resets every one of these fields.
        val switchedToMixAtStop = switchedToMix
        val restartedMidCallAtStop = captureRestartedMidCall
        val answeredAtStop = startedAtAnswerThisCall
        noteCallRoute() // the end of the call, before anything late can change it; the snapshot below is what judges the call
        val routeAtStop = callRoute
        val evidence = callEvidence.get() // ONE snapshot: every field below belongs to the same call
        val selfManagedAtStop = selfManagedStart
        val daemonLossAtStop = daemonLossNotified
        val handoffEndedAtStop = handoffEnded
        val callWallMsAtStop = captureStartedWallMs
        val neverStartedAtStop = captureNeverStartedNotified
        val captureStartedAtStop = captureStartedAt
        // Measured here, at the stop, so the time the job waits in the queue never counts as captured time.
        val capturedAtStop = android.os.SystemClock.elapsedRealtime() - captureStartedAt
        startedAtAnswerThisCall = false
        selfManagedStart = false
        currentState = RecordingServiceState.Standby(null)
        // A start that arrives while the worker is still stopping this capture waits for it instead of failing as "busy".
        DaemonSessionOwnership.beginRelease(activeSession)
        // Held until this call's finish has ended; the service leaves the foreground only when it is the last one (checklist 4).
        lateFinishesPending.incrementAndGet()
        val finishCall: (CallFinishQueue.Job?) -> Unit = finishCall@{ job ->
        val serviceHeldByThisCall = java.util.concurrent.atomic.AtomicBoolean(true)
        val leaveService = {
            if (serviceHeldByThisCall.compareAndSet(true, false)) {
                lateFinishesPending.decrementAndGet()
                val end = { endServiceIfIdle() }
                if (inline) end() else android.os.Handler(android.os.Looper.getMainLooper()).post { end() }
            }
        }
        try {
        // Release all resources held by the recording session, stopping the ADB transport and finalizing the recording file.
        try {
            activeSession.release()
        } finally {
            job?.markCaptureStopped() // phase A is over: the recorder is free for the next capture
        }
        // The route's end lines (the recorder's composite records, the spans, the verdict, the one summary line), now that the recorder has flushed. Before the call's mix is built, so the spans are in it.
        // The loopback arm that was held back while this call ran is done now (r5 M1), off the main thread.
        serviceScope.launch(Dispatchers.IO) { com.baba.callvault.utils.runCatchingSuspend { VoipCaptureController.resumeDeferred(applicationContext) } }
        // The route's own tick must be over first (bounded): the summary reads what the tick writes (r5 M2).
        routeFinishAtStop?.let { f -> runCatching { routeLoopAtStop?.awaitStopped(ROUTE_STOP_WAIT_MS); f(com.baba.callvault.data.health.CapturedCompositeTrace.take(activeSession.captureSessionId)) } }
        val farHeard = activeSession.farPartyHeard
        // What the carrier capture measured (review N28): published by the handoff encoder, or read from the
        // direct capture's diagnostics by release(). Null on the app-call capture, which has its own check, and
        // on a path that measures nothing; both read as "not measured".
        val levels = CapturedCaptureLevels.take(activeSession.captureSessionId).takeUnless { appCallMix }
        if (appCallMix || switchedToMixAtStop) {
            AppLogger.i(WifiCallRoute.TAG, "end appCallMix=$appCallMix farHeard=$farHeard bytes=${activeSession.lastCapturedByteCount}")
        }
        // Whether the call connected comes from the call itself: the start it was recorded from, or (outgoing, recorded from the
        // dial) the call-log row read after the call. Never the live setting (BabApps #432, N2-049, N2-100).
        // A capture restarted mid-call (Wi-Fi switch) is judged on its own clock, so the dial's answer offset does not apply: unknown. The app-call capture is left out on purpose: it has its own start.
        val connectionAtStart = if (restartedMidCallAtStop && !appCallMix) {
            Connection.Unknown
        } else {
            CallConnection.fromStart(
                isOutgoing = originalMetadata?.direction?.let { it == RecordingDirection.OUTGOING },
                startedAtAnswer = answeredAtStop,
            )
        }
        val connected = connectionAtStart is Connection.Yes
        // The one per-call snapshot, built at release time, before anything late runs: a call that starts during "Saving..." resets
        // these fields (selfManagedStart is reset right below), so nothing after this reads the live ones for this call.
        val mix = MixResult(appCallMix, farHeard, levels, connected, marks = marks, speakerTurns = CapturedSpeakerTurns.take(activeSession.captureSessionId), gaps = com.baba.callvault.data.health.CapturedGaps.take(activeSession.captureSessionId), sources = com.baba.callvault.data.health.CapturedSources.take(activeSession.captureSessionId), captureSessionId = activeSession.captureSessionId, route = routeAtStop,
            micBlocked = evidence.micBlocked || evidence.guard.micBlockedAtMs.isNotEmpty(),
            otherRecorders = evidence.otherRecorders, firstCallSinceBoot = evidence.firstCallSinceBoot,
            uptimeAtStartMs = evidence.uptimeAtStartMs, guard = evidence.guard, selfManagedStart = selfManagedAtStop, startedAtMs = startedAt?.time,
            handoffEnded = handoffEndedAtStop, daemonLoss = daemonLossAtStop || activeSession.recorderLostAtRelease, callAtMs = callWallMsAtStop.takeIf { it > 0L },
            neverStarted = neverStartedAtStop,
            speakerLevels = activeSession.mixSpeakerLevels, speakerLate = activeSession.speakerLate,
            speakerReadFailed = activeSession.speakerReadFailed,
            capturedMs = capturedAtStop,
            path = if (appCallMix) com.baba.callvault.services.recording.verdict.CapturePath.VOIP else activeSession.capturePath(),
            finish = activeSession.finishState, connection = connectionAtStart ?: Connection.Unknown,
            readFaultMs = activeSession.lastReadFaultMs, captureThreadDied = activeSession.lastCaptureThreadDied, helperDeath = activeSession.helperWatch.death, helperDiedAtMs = activeSession.helperWatch.diedAtMs,
            nearChannel = if (appCallMix) 0 else evidence.nearChannel,
            nearSource = if (appCallMix) com.baba.callvault.services.recording.verdict.CallFacts.NEAR_CERTAIN else evidence.nearSource,
            droppedTailMs = activeSession.droppedTailMs,
            offsetSource = when {
                connectionAtStart == null -> "call-log-pending"
                answeredAtStop -> "answer-wait"
                else -> "start"
            })
        val connectionNeedsCallLog = connectionAtStart == null
        // The end-of-call Microphone read starts NOW, at stop, in parallel; the after-call step joins it, after the late finish's wait.
        val endMicRead: EndMicRead? = if (mix.endMicReadWantedAtStop(activeSession.isFinishingLate)) {
            EndMicRead.start({ block -> lateFinishScope.launch(block = block) }, { MicPrivacy.readNow(applicationContext, "call end") }, android.os.SystemClock::elapsedRealtime)
        } else null
        val startedAtMsForLog = callWallMsAtStop.takeIf { it > 0L }
        // The steps below read what release() produced. When the handoff encoder was still writing at the call's end
        // (review C110), release() returned without closing or publishing; the file is finished in the background and these
        // steps then run on it, exactly as for any other call (call-log rename, after-call decision, routing).
        val afterRelease: () -> Unit = afterRelease@{
            // The file's own finish (a late handoff encoder finishes after release) and, for an outgoing call recorded from the dial,
            // the call-log row: both read here, off the main thread, and only now that the call is over.
            val mix = mix.resolvedAfterRelease(
                finish = activeSession.finishState.takeIf { activeSession.lateOutcome != AudioRecordingEngine.LateOutcome.NONE } ?: mix.finish,
                // A file finished late brings its own levels (the late handoff encoder's result, or the recorder's re-read line):
                // the ones taken at release were absent or not final (BabApps #432, #388 hole 3).
                // Also the scrcpy file's post-call decode (§2e), which runs with no late finish (lateOutcome NONE).
                levels = activeSession.lateLevels,
                droppedTailMs = activeSession.droppedTailMs, captureThreadDied = activeSession.lastCaptureThreadDied,
                connection = if (connectionNeedsCallLog) {
                    runCatching { readConnectionFromCallLog(mix, startedAtMsForLog, originalMetadata?.getBestNumber()) }
                        .onFailure { CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_CALL_LOG_LOOKUP_FAILED, Arg.failure(it))) }
                        .getOrDefault(Connection.Unknown)
                } else null,
            )
                .let { resolved ->
                    val read = endMicRead
                    if (read == null) {
                        resolved
                    } else {
                        // Joined here, after the late finish's wait (up to 60 s): the read was started at stop, so it is long done. A read that
                        // is not finished, failed or cancelled is NO reading; one that returned more than 3 s after the capture ended is dropped
                        // (withEndMicReading) and the line says so.
                        val taken = read.await(END_MIC_JOIN_MS)
                        CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_CALL_END, Arg.line(EndMicRead.describe(taken, resolved.captureEndElapsedMs()))))
                        val reading = taken?.state.blockedOrNull()
                        if (taken == null || reading == null) resolved else resolved.withEndMicReading(reading, taken.takenAtElapsedMs)
                    }
                }
            when (activeSession.lateOutcome) {
                AudioRecordingEngine.LateOutcome.FAILED_RAW_KEPT -> {
                    // The encoder never finished and its file does not open: not a recording, not Verified, and the raw audio is
                    // kept (never deleted). Said at once and counted as a failed call.
                    AppLogger.e(TAG, "The late handoff file does not open; the raw audio is kept and the call counts as failed")
                    CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_COUNTED_FAILED))
                    SpeakerTrackLog.carrier(applicationContext, null, mix)
                    notificationHelper.showErrorNotice(R.string.recording_error_late_finish_failed, NoticeRoute.PHONE)
                    recordHealth(0L, "the unfinished recording", mix, mix.callAtMs)
                    return@afterRelease
                }
                AudioRecordingEngine.LateOutcome.INTERRUPTED -> {
                    SpeakerTrackLog.carrier(applicationContext, null, mix)
                    AppLogger.w(TAG, "The late handoff finish was interrupted; the file is left for the cut-off rescue")
                    return@afterRelease
                }
                else -> Unit
            }
            // Read the URI AFTER release, never before. The destination document does not exist while the
            // call is in progress — the recording is staged to app-private storage and published by
            // release() — so reading it earlier yields null and silently skips everything downstream,
            // including the call-log rename fallback below.
            val uriToRename = activeSession.currentRecordingUri
            // Review N5 / 2026-11-20: a call kept in CallVault's own storage (the folder was not usable) takes the same
            // after-call steps, on its file. For a call saved into the folder this is just its document, as before.
            val finished: FinishedFile? = uriToRename?.let { FinishedFile.Document(it) }
                ?: activeSession.waitingRecording?.let { FinishedFile.Waiting(it) }
            if (activeSession.waitingEmpty) {
                SpeakerTrackLog.carrier(applicationContext, null, mix)
                AppLogger.e(TAG, "The waiting recording is empty (0 bytes) — capture never ran. Notifying instead of keeping it.")
                notifyEmptyCapture(mix.lost(daemonLossAtStop))
                recordHealth(0L, "the waiting recording", mix, mix.callAtMs)
            } else if (finished == null) {
                SpeakerTrackLog.carrier(applicationContext, null, mix)
                reportNoFile(activeSession, mix)
            }
            // If the initialization metadata do not contain a phone number, we attempt to query the call log as a fallback.
            // TODO: Remove this fallback logic once we have a more reliable way to get phone number (using a privileged shell and hidden api)
            val isHonorPreset = AppPreferences(applicationContext).getFileNameTemplate() == HONOR_DIALER_TEMPLATE
            if (originalMetadata != null && originalMetadata.rawPhoneNumber.isNullOrBlank() && finished != null) {
                AppLogger.d(TAG, "Recording ended without a phone number. Querying CallLog as a fallback to get more information...")
                // We use GlobalScope/IO because the Service's scope might be cancelled immediately in onDestroy.
                // Android gives the process some time to live, so this is safe for a few seconds.
                CoroutineScope(Dispatchers.IO).launch {
                    val rawNumber =
                        tryGetFinalNumberFromLog(applicationContext, originalMetadata.direction, startedAt)
                    val sanitizedRaw = PhoneNumberManager.sanitizeOemNumber(rawNumber) ?: ""
                    val finalNumber = if (sanitizedRaw.isNotBlank()) {
                        val parsed = phoneNumberManager.parsePhoneNumber(sanitizedRaw)
                        if (parsed != null) {
                            phoneNumberManager.formatToE164(parsed)
                        }
                        sanitizedRaw
                    } else {
                        sanitizedRaw
                    }
                    // finalUri tracks the URI after any rename attempt, for routing exactly once.
                    val finalUri: FinishedFile
                    if (finalNumber.isNotBlank()) {
                        val updatedMeta = originalMetadata.copy(rawPhoneNumber = finalNumber)
                        val stamp = startedAt ?: Date()
                        val nameStamp = if (isHonorPreset) {
                            honorCallStartFromLog(applicationContext, originalMetadata.direction, finalNumber, stamp) ?: stamp
                        } else stamp
                        val newName = RecordingFileNameFormatter.formatFileName(
                            applicationContext, updatedMeta, activeSession.currentCodecEnum,
                            startedAt = nameStamp
                        )
                        // Use DocumentsContract.renameDocument (NOT DocumentFile.renameTo): the latter is a
                        // SingleDocumentFile here and throws UnsupportedOperationException, while
                        // renameDocument is supported by ExternalStorageProvider and returns the new URI.
                        var renamedUri: FinishedFile? = null
                        try {
                            renamedUri = finished.renamedTo(newName)
                            if (renamedUri != null) {
                                AppLogger.d(TAG, "Successfully renamed wrongly detected anonymous recording to: $newName")
                            }
                        } catch (e: Exception) {
                            AppLogger.e(TAG, "Failed to rename file using CallLog fallback", e)
                        }
                        // renameDocument may return a new document URI; fall back to the original on failure.
                        finalUri = renamedUri ?: finished
                    } else {
                        AppLogger.d(TAG, "Call log confirmed the call is anonymous, or no actual number was found. Keeping file name as is.")
                        finalUri = finished
                    }
                    // Route exactly once, after any rename has been applied.
                    routeFinished(
                        finalUri, mimeType, activeSession.lastCapturedByteCount, originalMetadata.direction, mix
                    )
                }
            } else if (finished != null && originalMetadata != null && startedAt != null &&
                (isHonorPreset || originalMetadata.direction == RecordingDirection.OUTGOING)
            ) {
                CoroutineScope(Dispatchers.IO).launch {
                    // A call redirection app (e.g. Google Voice) gave this call a proxy number; the call log has the
                    // dialled one. Only needed when NEW_OUTGOING_CALL did not already settle it, see [RedirectedCall].
                    // TODO: one post-call step that reads this call's log entry once for the blank-number, redirected-number
                    //  and Honor-time cases, instead of three branches.
                    val logEntry = if (originalMetadata.direction == RecordingDirection.OUTGOING && !originalMetadata.isDialledNumberChecked) {
                        outgoingCallLogEntry(applicationContext, startedAt)
                    } else null
                    val dialled = logEntry?.let { RedirectedCall.dialledNumber(it, originalMetadata.rawPhoneNumber, PhoneNumberUtils::compare) }
                        ?.let { PhoneNumberManager.sanitizeOemNumber(it) }
                        ?.also { AppLogger.i(TAG, "Call log has '$it' for this call, the system gave '${originalMetadata.rawPhoneNumber}' (call redirection)") }
                    val metadata = if (dialled != null) {
                        RecordingMetadata.enrichMetadata(applicationContext, RecordingMetadata(dialled, originalMetadata.direction))
                    } else originalMetadata
                    // Honor's phone app links the file only if its name carries the call-log time (#56); see [HonorCallStart].
                    // When this call's entry was already read above, its DATE is that time.
                    val callStart = if (isHonorPreset) {
                        logEntry?.let { Date(it.date) }
                            ?: honorCallStartFromLog(applicationContext, metadata.direction, metadata.getBestNumber(), startedAt)
                    } else null
                    val movesTime = callStart != null && callStart.time / 1000 != startedAt.time / 1000
                    val finalUri = if (dialled != null || movesTime) {
                        val newName = RecordingFileNameFormatter.formatFileName(
                            applicationContext, metadata, activeSession.currentCodecEnum, startedAt = callStart ?: startedAt
                        )
                        val renamed = runCatching { finished.renamedTo(newName) }
                            .onFailure { AppLogger.e(TAG, "Could not rename the recording to its dialled number or call-log time", it) }
                            .getOrNull()
                        if (renamed != null) AppLogger.d(TAG, "Renamed to the dialled number or call-log time: '$newName'")
                        renamed ?: finished
                    } else {
                        finished
                    }
                    routeFinished(finalUri, mimeType, activeSession.lastCapturedByteCount, originalMetadata.direction, mix)
                }
            } else if (finished != null) {
                // Phone number was already known at recording start — no rename needed.
                // Route the file with its current name immediately (once).
                routeFinished(
                    finished, mimeType, activeSession.lastCapturedByteCount, originalMetadata?.direction, mix
                )
            }
        }
        // A capture AudioFlinger invalidated mid-call can leave the microphone indicator on with nothing recording;
        // a few seconds from now this looks, and replaces the daemon if it is safe to. See [MicOpAutoHeal].
        MicOpAutoHeal.scheduleAfterCall(applicationContext, CheckAfter.CARRIER_RECORDING)
        AppLogger.i(TAG, "The recording session has been stopped and resources have been released.")
        if (activeSession.isFinishingLate || connectionNeedsCallLog || endMicRead != null) {
            // Review C110: the handoff encoder was still writing at the call's end. The service stays in the foreground,
            // quietly, until the file is finished and the after-call steps have run, then stops itself. The job runs in [lateFinishScope],
            // which onDestroy does not cancel, and is counted in [lateFinishesPending] so an overlapping call cannot stop the service.
            // It does not run on the finish worker: the wait can take a minute, and the next call's stop must not queue behind it.
            AppLogger.i(TAG, "The handoff encoder is still finishing this call's file, or the call log is yet to be read; the service stays up until it is done")
            val postSaving = {
                if (currentState is RecordingServiceState.Standby) {
                    runCatching { startForegroundWithType(notificationHelper.getSavingNotification()) }
                        .onFailure { AppLogger.w(TAG, "Could not post the saving notice: ${it.message}") }
                }
            }
            if (inline) postSaving() else android.os.Handler(android.os.Looper.getMainLooper()).post { postSaving() }
            lateFinishScope.launch {
                LateFinishSteps.run(
                    complete = { activeSession.completeLateFinish() },
                    afterRelease = afterRelease,
                    endService = { leaveService() },
                )
            }
        } else {
            // The after-call steps (rename, publish, catalogue, verdict) can take seconds of file or SAF I/O. They run on their own
            // scope, after this call's phase A, so the next call's release never queues behind them (#279). Inline (onDestroy)
            // keeps them synchronous, as the process may be taken right after.
            val finishRest = { afterRelease(); leaveService() }
            if (inline) finishRest() else lateFinishScope.launch {
                try {
                    finishRest()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    leaveService()
                    throw e
                } catch (e: Throwable) {
                    AppLogger.e(TAG, "Finishing the call failed: ${e.message}", e)
                    leaveService()
                }
            }
        }
        } catch (e: Throwable) {
            // The finish worker must survive one call's failure, and the service must not be held for ever by it.
            AppLogger.e(TAG, "Finishing the call failed: ${e.message}", e)
            leaveService()
        }
        }
        if (inline) finishCall(null) else callFinishQueue.enqueue(lateFinishScope) { job -> finishCall(job) }
    }

    /** The end of a call's finish: the service leaves the foreground only when nothing is recording and no other call is still saving. */
    private fun endServiceIfIdle() {
        // A new call may have started while a finish was running: its recording owns the service now.
        if (ServiceForegroundPolicy.mayLeaveForeground(currentState is RecordingServiceState.Standby, lateFinishesPending.get())) {
            AppLogger.i(TAG, "Stopping foreground service. Goodbye >3")
            stopForeground(STOP_FOREGROUND_REMOVE)
            logOffMain(StatusNoticeSharing.removedLine(noticeSharing)) // #692 L2: a recorded call's notice too
            // Hands the shared notification back, so "Ready to record calls" replaces the finished call.
            SharedStatusNotice.release(SharedStatusNotice.Owner.CARRIER)
            stopSelf() // Stop the service since the session is over
        }
    }

    /**
     * The call-log DATE of the call just recorded, for the Honor preset (#56), or null when it cannot be found.
     * See [HonorCallStart] for the matching.
     */
    private suspend fun honorCallStartFromLog(
        context: Context,
        direction: RecordingDirection,
        number: String?,
        startedAt: Date
    ): Date? {
        val callStart = pollCallLog(context, startedAt.time - HonorCallStart.MAX_RING_MS, HONOR_LOG_ATTEMPTS) { rows ->
            HonorCallStart.pick(
                rows.map { HonorCallStart.LogEntry(it.date, it.number, it.direction) },
                startedAt.time, direction, number, PhoneNumberUtils::compare
            )
        }
        if (callStart == null) AppLogger.d(TAG, "No call-log entry matched this recording; keeping its own start time")
        return callStart?.let { Date(it) }
    }

    /** The call-log entry of the outgoing call just recorded, or null when it cannot be found. See [RedirectedCall]. */
    private suspend fun outgoingCallLogEntry(context: Context, startedAt: Date): RedirectedCall.LogEntry? {
        if (!PermissionChecks.hasCallLogPermission(context)) return null
        return pollCallLog(context, startedAt.time - RedirectedCall.MAX_CALL_LEAD_MS, REDIRECT_LOG_ATTEMPTS) { rows ->
            RedirectedCall.entryForCall(
                rows.filter { it.direction == RecordingDirection.OUTGOING }
                    .map { RedirectedCall.LogEntry(it.date, it.lastModified, it.number) },
                startedAt.time
            )
        }
    }

    /** One call-log row, as much of it as the post-call lookups need. */
    private data class CallLogRow(val date: Long, val lastModified: Long, val number: String, val direction: RecordingDirection)

    /**
     * Reads the incoming and outgoing calls since [since] until [pick] finds what it needs, up to [attempts] times
     * [HONOR_LOG_RETRY_MS] apart: the entry of the call that just ended is written only after it ends.
     */
    private suspend fun <T : Any> pollCallLog(context: Context, since: Long, attempts: Int, pick: (List<CallLogRow>) -> T?): T? {
        repeat(attempts) { attempt ->
            val rows = runCatching { readCallLogSince(context, since) }
                .onFailure { AppLogger.w(TAG, "Could not read the call log", it) }
                .getOrDefault(emptyList())
            pick(rows)?.let { return it }
            if (attempt < attempts - 1) delay(HONOR_LOG_RETRY_MS)
        }
        return null
    }

    private fun readCallLogSince(context: Context, since: Long): List<CallLogRow> =
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.DATE, CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.LAST_MODIFIED),
            "${CallLog.Calls.DATE} >= ?", arrayOf(since.toString()),
            "${CallLog.Calls.DATE} DESC"
        )?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val direction = when (cursor.getInt(2)) {
                        CallLog.Calls.INCOMING_TYPE -> RecordingDirection.INCOMING
                        CallLog.Calls.OUTGOING_TYPE -> RecordingDirection.OUTGOING
                        else -> continue
                    }
                    add(CallLogRow(cursor.getLong(0), cursor.getLong(3), cursor.getString(1).orEmpty(), direction))
                }
            }
        }.orEmpty()

    /**
     * The number of the call that just ended, from the call log, for a recording that started without one (review C59).
     * Only a call that began within [HonorCallStart.MAX_RING_MS] before this recording counts: the entry is written after the
     * call ends, and while it is late the newest older call used to be taken, naming this recording after another person.
     * Null when no row belongs to this call (the name is kept) or when the recording's start is unknown.
     */
    private suspend fun tryGetFinalNumberFromLog(
        context: Context,
        direction: RecordingDirection?,
        startedAt: Date?,
    ): String? {
        if (direction == null || startedAt == null || !PermissionChecks.hasCallLogPermission(context)) return null
        val start = startedAt.time
        val number = pollCallLog(context, LateNumberFromLog.since(start), LATE_NUMBER_LOG_ATTEMPTS) { rows ->
            LateNumberFromLog.pick(rows.map { LateNumberFromLog.Row(it.date, it.number, it.direction) }, direction, start)
        }
        if (number == null) AppLogger.d(TAG, "No call-log entry matched this recording; keeping its name")
        return number
    }

    /**
     * Writes the BCR-compatible details file beside a finished carrier recording.
     *
     * Everything it reports is read back out of the final file name rather than carried down from
     * the call, so the two capture paths derive it identically and neither can drift from the other.
     */
    private suspend fun writeMetadataSidecar(
        name: String, lastModified: Long, packageName: String, appCallMix: Boolean, gaps: List<com.baba.callvault.data.health.CapturedGap> = emptyList(),
        sources: List<com.baba.callvault.services.recording.callswitch.SourceSpan> = emptyList(),
    ) {
        // The local call-family mark (#320, #45), kept whether or not the details file is on: display, share and save read
        // it instead of listing the folder.
        com.baba.callvault.data.transcripts.CallFamilyMarks.record(applicationContext, name, appCallMix)
        val parsed = RecordingsRepository.parseName(name)
        MetadataSidecar.writeIfEnabled(
            context = applicationContext,
            folderUri = AppPreferences(applicationContext).getRecordingFolderUri(),
            audioName = name,
            timestampUnixMs = parsed.startedAtMillis ?: lastModified,
            packageName = packageName,
            direction = when (parsed.direction) {
                RecordingDirection.INCOMING -> "in"
                RecordingDirection.OUTGOING -> "out"
                else -> null
            },
            phoneNumber = parsed.number,
            contactName = parsed.contactName,
            durationSecsEncoded = null,
            // Carrier capture mixes the two directions onto channels whose order is an OEM detail, so
            // name the near side only when the learned mapping is trusted; null otherwise (issue #50).
            // The app-call capture puts the near side on the left by construction (#45).
            nearChannel = if (appCallMix) "A" else SpeakerTurnsRepository.trustedMap(applicationContext).nearChannelKey(),
            simSlot = simSlotFor(parsed.startedAtMillis ?: lastModified),
            // Marked where the near channel is decided, so a reader knows the channel layout's family (#320).
            appCallMix = appCallMix,
            gaps = gaps,
            sources = sources,
        )
    }

    /** The 1-based SIM slot of the call that started at [startedAt], when the opt-in SIM label is on; else null. */
    private fun simSlotFor(startedAt: Long): Int? {
        if (!AppPreferences(applicationContext).isShowSimLabelEnabled()) return null
        return SimLabels.forJustEnded(applicationContext, startedAt, getString(R.string.sim_label_word))?.slot
    }

    /**
     * Routes the final (post-rename) recording file to the configured storage destination via [StorageRouter].
     * Resolves the display name from the DocumentFile; if the DocumentFile cannot be resolved the call is a no-op.
     *
     * @param uri      The URI of the finalized recording file.
     * @param mimeType The MIME type of the recording (e.g. "audio/opus" or "audio/mp4a-latm").
     */
    private fun routeFinalRecording(
        uri: Uri,
        mimeType: String,
        knownByteCount: Long? = null,
        direction: RecordingDirection? = null,
        mix: MixResult = MixResult(appCallMix = false, farHeard = null),
    ) {
        val doc = DocumentFile.fromSingleUri(applicationContext, uri)
        val name = doc?.name
        SpeakerTrackLog.carrier(applicationContext, name, mix)
        if (doc == null || name == null) return
        // Prefer the exact captured count when we have it (staged recordings): a cloud destination like
        // Google Drive reports length 0 right after the write (async upload), which would otherwise make
        // a genuine recording look empty. Fall back to the document length for direct-to-SAF (local) files.
        val sizeBytes = knownByteCount ?: doc.length()
        // Only the engine's own measured count may delete a file: a provider's reported length can read short while it uploads.
        val trustedSize = knownByteCount != null
        // Judged ONCE for this recording; the notice, the stub check and the health card all read this one answer.
        val judged = mix.judged(sizeBytes, daemonLossNotified)
        val lastModified = doc.lastModified()
        // An empty file means capture never actually ran (typically: the daemon died right after
        // startRecording was dispatched — seen when Developer options is off and Wireless debugging
        // teardown kills the daemon). Surface an honest failure instead of cataloging an unplayable
        // entry and copying zero bytes to Drive.
        if (sizeBytes <= 0L) {
            AppLogger.e(TAG, "Recording '$name' is empty (0 bytes) — capture never ran. Deleting it and notifying instead of cataloging.")
            // The mid-call daemon-death warning is the more actionable message and shares the same
            // notification ID — don't overwrite it (and double-vibrate) with the empty-file variant.
            notifyEmptyCapture(mix.lost(daemonLossNotified))
            SafHelper.deleteDocument(doc, "the empty recording '$name'")
            recordHealth(sizeBytes, name, mix, mix.callAtMs, judged)
            return
        }
        // A header-only stub of a call that never connected holds no audio and no failure (BabApps #334): no notice, nothing kept.
        if (discardNotConnectedStub(name, judged, trustedSize)) {
            SafHelper.deleteDocument(doc, "the stub of a call that never connected '$name'")
            return
        }
        warnIfCutShortByFullStorage(name, mix.lost(daemonLossNotified))
        // Too short to be worth keeping, if the user asked for that. Before the catalog, the
        // transcription queue and StorageRouter — a recording discarded after any of those has
        // already cost a whisper run or a cloud upload, and would flicker through the Home list on
        // its way out. The duration comes from the container rather than the call log because the
        // call log has nothing to say about an app call, and this check must mean the same thing on
        // both capture paths.
        val minSeconds: Int = AppPreferences(this).getMinDurationSeconds()
        if (minSeconds > 0) {
            val durationMs: Long = CallEndLog.timedProbe(applicationContext, Arg.code(ProbePath.carrier), name) {
                AudioDecoder.durationMs(applicationContext, uri)
            }
            if (MinDurationPolicy.shouldDiscard(durationMs, minSeconds, DistributionFreeze.active(this))) {
                AppLogger.i(
                    TAG,
                    "Discarding '$name': ${durationMs}ms is under the ${minSeconds}s minimum."
                )
                // Always on (G12-A1, design §2.2): the call's one outcome line, so a missing recording is answerable with logging off.
                val tooShortLine: SafeLine = SafeLine.of(DecisionLines.PHONE_OUTCOME_TOO_SHORT, Arg.ms(durationMs), Arg.count(minSeconds), Arg.recording(name))
                CallEndLog.decision(applicationContext, tooShortLine)
                SafHelper.deleteDocument(doc, "the too-short recording '$name'")
                // Deliberately no notification. The whole point of the setting is not being told
                // about a misdial; a user who turned it on has already said they do not want these.
                // It is logged, so a support question about a missing recording is still answerable.
                // And noted as seen (review C113): a call the user's own setting discarded is not one the call-log
                // sweep may report as "not recorded".
                runCatching { SetupHealthStore(applicationContext).observeCall(System.currentTimeMillis()) }
                    .onFailure { AppLogger.w(TAG, "Could not note the discarded call as seen: ${it.message}") }
                return
            }
        }

        // Keep or delete after the call: decided ONCE, here, and both halves below follow it — the catalog
        // coroutine (details-file copy, transcription) and the synchronous Drive route after it. Held
        // before either starts, so no sweep can copy it in between. Not held — kept as in Keep mode — when
        // the question could not be shown or the hold could not be stored; see AfterCallDecision.tryHold.
        val isHeld = AfterCallDecision.tryHold(applicationContext, name, uri, mimeType, isVoip = false)
        reportMixOutcome(name, mix, judged)

        // Record this finished recording in CallVault's own catalog (the Home list's source of truth).
        // The file is on the device now, so this is the local copy; the copy/sweep workers later stamp
        // the Drive copy onto this same row by name. Done on a detached IO scope because the service may
        // be torn down right after (the process is given a few seconds to live — same rationale as the
        // CallLog fallback above). Written for every storage target, regardless of where the file lands.
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val catalogStartLine: SafeLine = CallEndLog.catalogStart(name, sizeBytes)
                CallEndLog.record(applicationContext, catalogStartLine)
                val catalogStartedAt = android.os.SystemClock.elapsedRealtime()
                val catalogFailure = RecordingCatalog.recordLocalReporting(applicationContext, name, uri, sizeBytes, lastModified, com.baba.callvault.data.recordings.db.RecordingOrigin.RECORDED)
                val catalogEndLine: SafeLine = CallEndLog.catalogEnd(name, sizeBytes, android.os.SystemClock.elapsedRealtime() - catalogStartedAt, catalogFailure)
                CallEndLog.record(applicationContext, catalogEndLine)
                // Marks are keyed to the FINAL name, for the same reason the sidecar is: an anonymous
                // number gets renamed from the call log after the call, and rows written mid-call would
                // point at a recording that no longer exists.
                FlagRepository.save(applicationContext, name, mix.marks)
                // Collect the speaker turns BEFORE the details file and before transcription is queued,
                // never after. A transcript labels its segments from these turns, so they have to be on
                // disk by the time whisper starts; and the details file now carries them too (issue #50),
                // so it has to run after this or it would write a file with no turns in it.
                //
                // The daemon gathered them during the call, from the two capture channels before the
                // mono downmix averaged them away. They cannot be recovered from the finished file —
                // it is mono — so this is the only moment they can be collected at all.
                // Not "outgoing" for the app-call capture: its channel layout is fixed, and feeding it to
                // the learned carrier mapping would teach that mapping the wrong thing.
                SpeakerTurnsRepository.collectAfterCall(
                    applicationContext, name, mix.turnsNow(), outgoing = direction == RecordingDirection.OUTGOING && !mix.appCallMix
                )
                // The BCR-compatible details file, when the user asked for one. Driven off the FINAL
                // name, after any call-log rename: a sidecar written against the pre-rename name would
                // sit beside nothing and be invisible to every tool that looks for it. After the turns
                // above, so the `callvault` block can carry them.
                writeMetadataSidecar(name, lastModified, "com.android.phone", mix.appCallMix, mix.gapsNow(), mix.sources)
                // While a keep-or-delete answer is pending, neither hand-off runs: AfterCallDecision.keep
                // runs both (and the Drive route below) once the user says keep.
                if (!isHeld || AfterCallDecision.backsUpWhileHeld(applicationContext)) {
                    // Route the .json details to Drive too (issue #49). Must be here, after the write above,
                    // because the audio's StorageRouter.route runs synchronously below while this coroutine is
                    // still going — routing the sidecar from there could fire before the file exists. In
                    // IMMEDIATE mode only; DAILY/WEEKLY copy it in the folder sweep. No-op if the user did not
                    // ask for a details file (nothing to find).
                    StorageRouter.routeSidecar(
                        applicationContext, name, MetadataSidecar.sidecarNameFor(name), "application/json"
                    )
                    // After the catalog entry exists, never before: the transcription runner resolves the
                    // audio through the catalog, so queueing first would race it to "no longer in the catalog".
                    if (!isHeld) TranscriptionScheduler.transcribeAfterCallIfEnabled(applicationContext, name)
                }
                // Draw it now rather than when the user opens it, and read the audio's own length once (BabApps #530); this phone has just come
                // off a call, and they have not asked to wait for anything yet.
                com.baba.callvault.system.storage.FinishedCallLength.waveformAndLength(applicationContext, name, uri)
            } finally {
                // Last, once the catalog row exists: Keep runs the transcription, which resolves the audio
                // through the catalog and would otherwise race it. In a finally, so a step above that throws
                // can never leave a held recording with no question (its 24-hour check is already scheduled).
                if (isHeld) AfterCallDecision.ask(applicationContext, name)
            }
        }
        recordHealth(sizeBytes, name, mix, mix.callAtMs, judged)
        AfterCallDecision.routeAtCallEnd(applicationContext, uri, name, mimeType, isHeld) // held: only with backup on (BabApps #548)
    }

    /**
     * Review C37: a capture that left no file to route (the staged recording held no audio) is told to the user and
     * counted, once; a publish that failed with the file kept for rescue is only written to the always-on log, as the
     * recording is not lost. Reporting only, after the stop.
     */
    private fun reportNoFile(engine: AudioRecordingEngine, mix: MixResult) {
        val capturedMs = mix.capturedMs ?: (android.os.SystemClock.elapsedRealtime() - captureStartedAt)
        val plan = NoFileReport.plan(engine.capturedNothing, mix.neverStarted(captureNeverStartedNotified), capturedMs, engine.rescueHasFile)
        if (plan.rescueOwns) {
            CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_RESCUE_PUBLISHES))
            return
        }
        CallEndLog.record(
            applicationContext,
            SafeLine.of(
                CallLines.FGS_NO_FILE,
                Arg.flag(engine.capturedNothing), Arg.ms(capturedMs),
                Arg.flag(mix.lost(daemonLossNotified)), Arg.flag(mix.neverStarted(captureNeverStartedNotified)),
                Arg.flag(plan.notify), Arg.flag(plan.recordHealth),
            ),
        )
        if (plan.notify) notifyEmptyCapture(mix.lost(daemonLossNotified))
        if (plan.recordHealth) recordHealth(0L, "the empty capture", mix, mix.callAtMs)
    }
    /**
     * The "capture never ran" notice. Not over the mid-call daemon-death warning, which is the more actionable message
     * and shares the same notification id (don't overwrite it and double-vibrate).
     */
    private fun notifyEmptyCapture(lost: Boolean = daemonLossNotified) {
        // A full phone is named only when the facts say so (review R2): low at call start, almost nothing now, no daemon
        // death known, folder on the measured volume. Otherwise the advice below stays, so no real fault is hidden.
        val free = FreeSpaceMonitor.freeBytes(applicationContext)
        val cause = FreeSpacePolicy.emptyCaptureCause(
            lowAtCallStart = FreeSpaceMonitor.lowAtCallStart,
            freeNowBytes = free,
            daemonLossKnown = lost,
            folderOnPhoneStorage = FreeSpaceMonitor.folderOnPhoneStorage(applicationContext),
        )
        val freeNow: Arg = if (free < 0) {
            CallWords.word(CallLines.FGS_FREE_UNKNOWN)
        } else {
            Arg.line(SafeLine.of(CallLines.FGS_FREE_MB, Arg.count((free / (1024 * 1024)).toInt())))
        }
        CallEndLog.record(
            applicationContext,
            SafeLine.of(
                CallLines.FGS_EMPTY_RECORDING,
                freeNow, CallWords.triState(FreeSpaceMonitor.lowAtCallStart), Arg.flag(lost),
                Arg.line(FreeSpaceMonitor.volumeNote(applicationContext)), Arg.code(cause),
            ),
        )
        if (cause == FreeSpacePolicy.EmptyCause.STORAGE_FULL) {
            if (!lost) notificationHelper.showErrorNotice(R.string.storage_full_empty_text, NoticeRoute.PHONE)
            return
        }
        if (!lost) {
            // The advice has to match the mode. Telling a Shizuku user to check Developer options
            // and Wireless debugging sends them to settings they have never touched and do not need,
            // and away from the one thing that is actually actionable: whether Shizuku is running.
            val emptyFileMessage =
                if (AppPreferences(this).getPrivilegedMode().needsShizuku) {
                    R.string.recording_error_empty_file_shizuku
                } else {
                    R.string.recording_error_empty_file
                }
            notificationHelper.showErrorNotice(emptyFileMessage, NoticeRoute.PHONE)
        }
    }
    /**
     * A free-space warning when a call ends with almost no room left. It does NOT claim the call was cut short: a
     * complete long call also ends on a nearly full phone. The file is kept as it is (review R2).
     */
    private fun warnIfCutShortByFullStorage(name: String, lost: Boolean = daemonLossNotified) {
        val free = FreeSpaceMonitor.freeBytes(applicationContext)
        if (!FreeSpacePolicy.mayHaveBeenCutShort(free)) return
        val shownName = Arg.recording(name)
        CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_CUT_SHORT, Arg.count((free / (1024 * 1024)).toInt()), shownName))
        if (!lost) notificationHelper.showErrorNotice(R.string.storage_full_cut_short_text, NoticeRoute.PHONE)
    }
    /** Both sides or a failure, never a quiet near-only success (#45), for a Wi-Fi call recorded as an app call. */
    private fun reportMixOutcome(name: String, mix: MixResult, judged: JudgedCall) {
        reportCarrierLevels(name, mix, judged)
        // The file is kept, as an app call that came out one-sided is, and the health card records it as one-sided.
        if (mix.appCallMix && mix.farHeard == false) {
            AppLogger.e(WifiCallRoute.TAG, "Wi-Fi call '$name': the other side was not heard — only the user's side is on it")
            notificationHelper.showErrorNotice(R.string.wifi_call_one_sided, NoticeRoute.PHONE)
        } else if (mix.appCallMix && mix.farHeard == null) {
            // Unknown is not a success. A lost recorder has already said so, more usefully.
            AppLogger.e(WifiCallRoute.TAG, "Wi-Fi call '$name': could not check that the other side was heard")
            if (!mix.lost(daemonLossNotified)) notificationHelper.showErrorNotice(R.string.wifi_call_far_unknown, NoticeRoute.PHONE)
        }
    }
    /**
     * Review N28: a carrier recording is judged on what the capture measured. One always-on line per call with the
     * levels (so "why was my call flagged / not flagged" can be answered from a report), and a silent call is said so,
     * never stored as a success. The file is kept: the user may still want to look at it.
     */
    private fun reportCarrierLevels(name: String, mix: MixResult, judged: JudgedCall) {
        if (mix.appCallMix) return
        val levels = mix.levels
        if (levels == null) {
            val shownName = Arg.recording(name)
            CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_LEVELS_NOT_MEASURED, shownName))
            return
        }
        // The data the verdict read, not a second verdict: the verdict line says what it made of it.
        val noSound = judged.outcome is CallOutcome.Failed && (judged.outcome as CallOutcome.Failed).reason in noSoundReasons
        val noSoundTail: Arg = if (noSound) {
            val recorders: Arg = mix.otherRecorders
                ?.let { pkgs -> Arg.line(SafeLine.of(CallLines.OTHER_REC_LIST, Arg.list(pkgs.map { Arg.pkg(it) }, ListSep.COMMA_TIGHT))) }
                ?: CallWords.word(CallLines.FGS_RECORDERS_NOT_READ)
            Arg.line(SafeLine.of(CallLines.FGS_LEVELS_NO_SOUND_TAIL, recorders, Arg.line(BootCallMarker.line(mix.firstCallSinceBoot, mix.uptimeAtStartMs))))
        } else {
            CallWords.word(CallLines.WORD_EMPTY)
        }
        val micAccess = CallWords.word(if (mix.micBlocked) CallLines.FGS_MIC_OFF_QUICK_SETTINGS else CallLines.MIC_ACCESS_NOT_OFF)
        val levelsLine: SafeLine = SafeLine.of(
            CallLines.FGS_LEVELS_LINE,
            Arg.recording(name), Arg.line(CaptureLevelsLine.of(levels)), Arg.code(mix.route), Arg.flag(mix.callConnected), micAccess, noSoundTail,
        )
        CallEndLog.record(applicationContext, levelsLine)
        if (mix.lost(daemonLossNotified)) return
        // The notice is the verdict's, the same one the Home card is built from (BabApps #432).
        VerdictNotice.noticeRes(judged.outcome)?.let { notificationHelper.showErrorNotice(it, NoticeRoute.PHONE) }
        // The post is bounded (0.5 s) but is still a wait, and this may run on the thread that routes the file (which may be main): off it.
        lateFinishScope.launch { sayGaps(judged, mix) }
    }
    /**
     * The one statement about the gaps a takeover left in this file (G02-D2, #400, r3 H3), for every gap of the call: made here, at the end, from the same
     * level record the verdict read. A notice that cannot be shown (notifications blocked or the channel off) is said in the always-on log, and the Home
     * card states the same text in the app ([recordHealth]), so it never depends on the notification alone.
     */
    private fun sayGaps(judged: JudgedCall, mix: MixResult) {
        val say = com.baba.callvault.services.recording.verdict.GapStatement.of(judged.outcome, judged.facts.track, mix.gapUncheckedNow()) ?: return
        if (!com.baba.callvault.services.recording.handoff.TakeoverNotice.post(applicationContext, say.seconds, say.unchecked)) {
            CallEndLog.record(applicationContext, SafeLine.of(com.baba.callvault.utils.safelog.templates.MiscLines.CONT_NOTICE_SKIPPED))
        }
    }

    private val noSoundReasons = setOf(
        FailureReason.NO_SOUND, FailureReason.NO_SOUND_BLUETOOTH, FailureReason.NO_SOUND_MIC_OFF, FailureReason.NO_SOUND_OTHER_APP,
    )

    /**
     * True (and the call counted as seen, with one log line) when the file is a header-only stub of a call that never connected:
     * nothing to keep and nothing to warn about. The caller deletes the stub.
     */
    private fun discardNotConnectedStub(name: String, judged: JudgedCall, trustedSize: Boolean): Boolean {
        if (!trustedSize || !CallVerdict.isDiscardableStub(judged.facts, judged.outcome)) return false
        val stubLine: SafeLine = SafeLine.of(DecisionLines.PHONE_VERDICT_STUB, Arg.recording(name), Arg.line(CallVerdict.evidence(judged.facts, judged.outcome)))
        CallEndLog.decision(applicationContext, stubLine)
        runCatching { SetupHealthStore(applicationContext).observeCall(System.currentTimeMillis()) }
            .onFailure { AppLogger.w(TAG, "Could not note the call that never connected as seen: ${it.message}") }
        return true
    }

    /** A finished carrier recording: its document in the folder, or its file in waiting storage (review N5). */
    private sealed interface FinishedFile {
        data class Document(val uri: Uri) : FinishedFile
        data class Waiting(val file: java.io.File) : FinishedFile
    }

    /** The call-log rename: of the document exactly as before, or of the name a waiting recording will be saved under. */
    private fun FinishedFile.renamedTo(newName: String): FinishedFile? = when (this) {
        is FinishedFile.Document ->
            DocumentsContract.renameDocument(applicationContext.contentResolver, uri, newName)?.let { FinishedFile.Document(it) }
        is FinishedFile.Waiting -> if (WaitingRecordings.rename(file, newName)) this else null
    }

    private fun routeFinished(
        target: FinishedFile,
        mimeType: String,
        knownByteCount: Long? = null,
        direction: RecordingDirection? = null,
        mix: MixResult = MixResult(appCallMix = false, farHeard = null),
    ) {
        if (!RecordingPolicy.isSilentSelfManagedCandidate(mix.selfManagedStart, mix.silence, mix.lost(daemonLossNotified))) {
            routeNormally(target, mimeType, knownByteCount, direction, mix)
            return
        }
        val lost = mix.lost(daemonLossNotified) // the call's own snapshot: a new call resets the live field while the call log is polled
        // Silent and started for a call named self-managed: a real carrier call has a row in the phone's call log, a
        // Meet or Slack call does not (audit #9). Detached scope, like the other end-of-call steps: the service stops now.
        CoroutineScope(Dispatchers.IO).launch {
            val row = carrierRowFor(mix.startedAtMs)
            CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_SELF_MANAGED_ROW, Arg.code(row)))
            if (RecordingPolicy.discardsSilentSelfManagedCall(mix.selfManagedStart, mix.silence, lost, row)) {
                discardSilentSelfManaged(target, mix)
            } else {
                routeNormally(target, mimeType, knownByteCount, direction, mix)
            }
        }
    }

    private fun routeNormally(target: FinishedFile, mimeType: String, knownByteCount: Long?, direction: RecordingDirection?, mix: MixResult) {
        when (target) {
            is FinishedFile.Document -> routeFinalRecording(target.uri, mimeType, knownByteCount, direction, mix)
            is FinishedFile.Waiting -> routeWaitingRecording(target.file, mimeType, knownByteCount, direction, mix)
        }
    }

    /**
     * The call log's answer for a recording that started at [startedAtMs], polled because Telecom writes the row of a call
     * after it ends. Present as soon as a row shows; absent only after a readable log held none for every try; unreadable
     * or an unknown start is unknown, which keeps the recording.
     */
    private suspend fun carrierRowFor(startedAtMs: Long?): SelfManagedCallLogCheck.Row {
        if (startedAtMs == null) return SelfManagedCallLogCheck.Row.UNKNOWN
        var last = SelfManagedCallLogCheck.Row.UNKNOWN
        repeat(SELF_MANAGED_LOG_ATTEMPTS) { attempt ->
            val rows = PhoneCallReader.sinceOrNull(applicationContext, System.currentTimeMillis() - SelfManagedCallLogCheck.LOOKBACK_MS)
            last = SelfManagedCallLogCheck.rowFor(rows, startedAtMs)
            if (last != SelfManagedCallLogCheck.Row.ABSENT) return last
            if (attempt < SELF_MANAGED_LOG_ATTEMPTS - 1) delay(HONOR_LOG_RETRY_MS)
        }
        return last
    }

    /**
     * Audit #9 (N29): a recording started for a self-managed app call (Meet, Slack) that the silence check found silent.
     * Thrown away with no notice and nothing in the health card; the always-on line says why, with the levels, so a
     * real carrier call wrongly named self-managed can still be found in a report.
     */
    private fun discardSilentSelfManaged(target: FinishedFile, mix: MixResult) {
        val levels: Arg = mix.levels?.let { Arg.line(CaptureLevelsLine.of(it)) } ?: CallWords.word(CallEndLines.UNREAD_VALUE)
        val name = when (target) {
            is FinishedFile.Document -> DocumentFile.fromSingleUri(applicationContext, target.uri)?.name
            is FinishedFile.Waiting -> target.file.name
        }
        SpeakerTrackLog.carrier(applicationContext, name, mix)
        val recording: Arg = name?.let { Arg.recording(it) } ?: CallWords.word(CallLines.WORD_EMPTY)
        CallEndLog.decision(applicationContext, SafeLine.of(DecisionLines.PHONE_SELF_MANAGED_DISCARDED, recording, levels))
        when (target) {
            is FinishedFile.Document ->
                SafHelper.deleteDocument(DocumentFile.fromSingleUri(applicationContext, target.uri), "the silent self-managed call recording")
            is FinishedFile.Waiting -> StagingNote.deleteWithNote(target.file)
        }
        // Seen, so the call-log sweep does not report it as a call that should have been recorded (as C113).
        runCatching { SetupHealthStore(applicationContext).observeCall(System.currentTimeMillis()) }
            .onFailure { AppLogger.w(TAG, "Could not note the discarded call as seen: ${it.message}") }
    }

    /**
     * [routeFinalRecording] for a call kept in waiting storage (review 2026-11-20): what only exists now (marks, speaker
     * turns), the minimum-duration setting, the Wi-Fi-call checks and the health card, here; the details file, the
     * keep-or-delete question, the library entry, transcription and the Drive copy when it is saved into a folder
     * ([com.baba.callvault.system.storage.WaitingRecordingsWorker]).
     */
    private fun routeWaitingRecording(file: java.io.File, mimeType: String, knownByteCount: Long?, direction: RecordingDirection?, mix: MixResult) {
        val name = WaitingNote.read(file)?.note?.fileName ?: file.name
        SpeakerTrackLog.carrier(applicationContext, name, mix)
        val sizeBytes = knownByteCount ?: file.length()
        CoroutineScope(Dispatchers.IO).launch {
            val kept = WaitingCallSteps.atCallEnd(
                applicationContext, file, name, ProbePath.carrier,
                outgoingForTurns = direction == RecordingDirection.OUTGOING && !mix.appCallMix,
                marks = mix.marks,
                turns = mix.turnsNow(),
            )
            if (!kept) return@launch
            val judged = mix.judged(sizeBytes, daemonLossNotified)
            // The waiting file is CallVault's own, and its length is read from it here: a trusted count.
            if (discardNotConnectedStub(name, judged, trustedSize = true)) {
                StagingNote.deleteWithNote(file)
                return@launch
            }
            reportMixOutcome(name, mix, judged)
            recordHealth(sizeBytes, name, mix, mix.callAtMs, judged)
            WaitingRecordings.ready(
                applicationContext, file, mimeType, WaitingRecordings.Kind.PHONE_CALL,
                WaitingNote.Extras(isVoip = false, appCallMix = mix.appCallMix, direction = null),
            )
        }
    }
    /**
     * Records what this call proved, for the Home status card, from the one verdict (BabApps #432). Best-effort: a store that
     * cannot be written leaves the previous state rather than corrupting it. Always writes one CallEndLog line with the evidence
     * the verdict was built from, so a report can answer "why was this call flagged, or not".
     */
    private fun recordHealth(
        sizeBytes: Long, name: String, mix: MixResult, callAtMs: Long?,
        judged: JudgedCall = mix.judged(sizeBytes, daemonLossNotified),
    ) {
        runCatching {
            val verdictLine: SafeLine = SafeLine.of(DecisionLines.PHONE_VERDICT, Arg.recording(name), Arg.line(CallVerdict.evidence(judged.facts, judged.outcome)))
            CallEndLog.decision(applicationContext, verdictLine)
            // The same dead channel on call after call is structural, not a lost side: one line when it repeats.
            val track = judged.facts.track
            val dead = track?.let { CallVerdict.deadChannel(it, 0, it.windows) }
            // Prefs I/O: never on the thread that routes the file (that may be main).
            lateFinishScope.launch { noteDeadChannel(dead) }
            val gap = com.baba.callvault.services.recording.verdict.GapStatement.of(judged.outcome, judged.facts.track, mix.gapUncheckedNow())
            SetupHealthStore(applicationContext)
                .record(judged.outcome, System.currentTimeMillis(), name, SetupFingerprint.of(appPreferences), callAt = callAtMs, gapSeconds = gap?.seconds ?: 0, gapUnchecked = gap?.unchecked == true)
            NoticeClearing.afterOutcome(applicationContext, NoticeRoute.PHONE, judged.outcome)
        }.onFailure { AppLogger.w(TAG, "Could not record setup health for '$name': ${it.message}") }
    }
    /** The near channel and its source from the learned map or the user's override, or null if it cannot be read. Blocking prefs I/O; IO only. */
    private fun resolveNearChannel(): Pair<Int?, String>? =
        runCatching { NearChannel.resolve(applicationContext, AppPreferences(applicationContext).getSpeakerMapOverride()) }.getOrNull()

    /** Blocking prefs I/O and one log line; only ever called from an IO coroutine. Never throws. */
    private fun noteDeadChannel(dead: Int?) {
        runCatching { DeadChannelTally(applicationContext).noteLine(dead) }.getOrNull()?.let { CallEndLog.record(applicationContext, it) }
    }

    /**
     * The call-log row of the outgoing call just recorded from the dial, to tell whether it ever connected (BabApps #432, N2-049).
     * Bounded at [CALL_LOG_CONNECTION_BOUND_MS]; Telecom writes the row after the call ends, so it is polled until it shows.
     * Blocking: only ever called off the main thread. A log that cannot be read is [Connection.Unknown], never "not connected".
     */
    private fun readConnectionFromCallLog(mix: MixResult, startedAtWallMs: Long?, number: String?): Connection {
        if (startedAtWallMs == null || !PermissionChecks.hasCallLogPermission(applicationContext)) {
            val impossible: SafeLine = SafeLine.of(
                if (startedAtWallMs == null) CallLines.FGS_LOG_NOT_POSSIBLE_NO_START else CallLines.FGS_LOG_NOT_POSSIBLE_NO_PERMISSION,
            )
            CallEndLog.record(applicationContext, impossible)
            return Connection.Unknown
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + CALL_LOG_CONNECTION_BOUND_MS
        var tries = 0
        while (true) {
            tries++
            val rows = PhoneCallReader.sinceOrNull(applicationContext, startedAtWallMs - CALL_LOG_LOOKBACK_MS)
            val read = CallConnection.fromCallLogDetailed(rows, startedAtWallMs, mix.capturedMs ?: 0L, number)
            val out = read.connection != Connection.Unknown
            if (out || android.os.SystemClock.elapsedRealtime() + CALL_LOG_RETRY_MS >= deadline) {
                // Never the number: what the lookup saw.
                val connection = CallWords.word(
                    when (read.connection) {
                        is Connection.Yes -> CallLines.FGS_LOG_CONNECTED
                        Connection.No -> CallLines.FGS_LOG_NEVER_CONNECTED
                        Connection.Unknown -> CallLines.WORD_UNKNOWN
                    },
                )
                CallEndLog.record(
                    applicationContext,
                    SafeLine.of(
                        CallLines.FGS_LOG_LOOKUP,
                        Arg.count(read.rowsSeen), Arg.count(read.matched), Arg.seconds(read.durationSeconds), Arg.count(tries), connection,
                    ),
                )
                return read.connection
            }
            try {
                Thread.sleep(CALL_LOG_RETRY_MS)
            } catch (e: InterruptedException) {
                // Put the flag back for whoever interrupted, and say the answer is not known: the after-call steps still run.
                Thread.currentThread().interrupt()
                CallEndLog.record(applicationContext, SafeLine.of(CallLines.FGS_LOG_INTERRUPTED, Arg.count(tries)))
                return Connection.Unknown
            }
        }
    }

    /**
     * Updates the foreground service notification based on the current state (Recording or Standby).
     */
    private fun updateNotification() {
        // Stopping: the notification is on its way out, and posting it again would flash a state the
        // user has no use for — or re-promote a service that has already stopped itself.
        if (isShuttingDown) return
        val notification = notificationHelper.getNotification(currentState, SimNotice.label)
        startForegroundWithType(notification)
    }


    /** startForeground under the id [StatusNoticeSharing.claimId] picks, with the foreground type for this Android version. */
    private fun startForegroundWithType(notification: Notification) {
        startForeground(StatusNoticeSharing.claimId(noticeSharing, notification), notification, StatusNoticeSharing.foregroundType(Build.VERSION.SDK_INT))
    }
}

/** A Microphone-access reading taken longer than this after the capture ended is not evidence about the call. */
internal const val MIC_READ_MAX_AGE_AFTER_END_MS = 3_000L

/** What the one verdict was given and what it made of it, for one finished call. */
internal data class JudgedCall(val facts: com.baba.callvault.services.recording.verdict.CallFacts, val outcome: com.baba.callvault.data.health.CallOutcome)

/** How a finished carrier recording was captured, for the end-of-call checks (#45). */
internal data class MixResult(
    val appCallMix: Boolean,
    val farHeard: Boolean?,
    val levels: CaptureLevels? = null,
    /** The call had connected when its recording began (from the call itself: the start it was recorded from, or the call log). */
    val callConnected: Boolean = true,
    /** The strongest audio route seen during the call, snapshotted at its end (BabApps #416). */
    val route: CallAudioRoute = CallAudioRoute.UNKNOWN,
    /** The Microphone access toggle was off at the start or the end of the call (BabApps #409), snapshotted at its end. */
    val micBlocked: Boolean = false,
    /** Other apps recording during the call (BabApps #410); null when it could not be read. */
    val otherRecorders: List<String>? = null,
    /** The first call CallVault saw since the phone booted; null when unknown. */
    val firstCallSinceBoot: Boolean? = null,
    val uptimeAtStartMs: Long = -1L,
    /** The last time the mic was muted or the call on hold (elapsed-realtime ms; -1 none): such a quiet stretch is the user's or the other side's. */
    val guard: CallGuardSampler.Seen = CallGuardSampler.Seen(),
    /** Started for a call named self-managed (Meet, Slack) with app-call recording off (audit #9). */
    val selfManagedStart: Boolean = false,
    /** When the recording started (epoch ms), to match the call log; null when unknown. */
    val startedAtMs: Long? = null,
    /** Snapshots taken when the call ended (see [EndSnapshot]); null reads the live field. */
    val daemonLoss: Boolean? = null,
    val handoffEnded: Boolean = false,
    val callAtMs: Long? = null,
    val neverStarted: Boolean? = null,
    /** How long the capture ran, taken at call end. */
    val capturedMs: Long? = null,
    /** Which capture path produced the file (BabApps #432). */
    val path: com.baba.callvault.services.recording.verdict.CapturePath = com.baba.callvault.services.recording.verdict.CapturePath.DIRECT,
    /** Whether the container was known to be finished, taken at release. */
    val finish: com.baba.callvault.services.recording.verdict.FinishState = com.baba.callvault.services.recording.verdict.FinishState.UNKNOWN,
    /** Whether the call connected, from the call itself. */
    val connection: com.baba.callvault.services.recording.verdict.Connection = com.baba.callvault.services.recording.verdict.Connection.Unknown,
    /** The longest run of failed capture reads, in ms. */
    val readFaultMs: Long = 0L, val captureThreadDied: Boolean = false, val helperDeath: com.baba.callvault.services.recording.verdict.HelperDeath? = null, val helperDiedAtMs: Long = -1L, // the second: a capture thread died (BabApps #185, C38); then whether the recorder helper died mid-call and when (#685)
    /** Audio the handoff drain dropped at the end of the call (BabApps #432 round 2, B1-3), in ms. */
    val droppedTailMs: Long = 0L,
    /** Where the connection came from: start, answer-wait, call-log or none (for the verdict line). */
    val offsetSource: String = "none",
    /** Which channel is the user's own side, when known (BabApps #432); null for a carrier call until the app has learned it. */
    val nearChannel: Int? = null,
    val nearSource: String = "unknown",
    /** The marks the user placed during this call, taken at the stop and carried with it (N2-007). */
    val marks: List<Long> = emptyList(),
    /** The speaker turns this call's capture measured, taken at the stop (N2-050); a late encoder's are taken by [turnsNow]. */
    val speakerTurns: String = "",
    val speakerLevels: CaptureLevels? = null,
    val speakerLate: Boolean = false,
    val speakerReadFailed: Boolean = false,
    /** The takeover gaps this call's file holds, taken at the stop (r2 H3); a late encoder's are taken by [gapsNow]. */
    val gaps: List<com.baba.callvault.data.health.CapturedGap> = emptyList(),
    /** The source spans of a call whose far source changed (G02-D3, `callvault.sources[]`); empty for a call that never switched. */
    val sources: List<com.baba.callvault.services.recording.callswitch.SourceSpan> = emptyList(),
    /** The capture session the turns of a late finish are published under. */
    val captureSessionId: Long = com.baba.callvault.server.CaptureSessionIds.NONE,
) {
    /** The gaps taken at the stop, or, when a late encoder finished after it, that call's own entry (never another call's). */
    fun gapsNow(): List<com.baba.callvault.data.health.CapturedGap> = gaps.ifEmpty { com.baba.callvault.data.health.CapturedGaps.take(captureSessionId) }

    /** Whether the takeover's both-sides check never passed for this call (the audio after its first gap was not checked); read, never taken (r3 H3). */
    fun gapUncheckedNow(): Boolean = com.baba.callvault.data.health.CapturedGaps.uncheckedNow(captureSessionId)

    /** The turns taken at the stop, or, when a late encoder finished after it, that call's own entry (never another call's). */
    fun turnsNow(): String = speakerTurns.ifBlank { CapturedSpeakerTurns.take(captureSessionId) }

    /**
     * Everything the one verdict reads, as one immutable snapshot (BabApps #432). The sampler's times are elapsed-realtime ms; the
     * verdict's are ms from the start of the capture, so they are shifted here by [uptimeAtStartMs]. A start that is not known
     * leaves the spans out and says the hold state cannot be told.
     */
    fun facts(sizeBytes: Long, liveDaemonLoss: Boolean = false): com.baba.callvault.services.recording.verdict.CallFacts {
        val startKnown = uptimeAtStartMs >= 0L
        fun rel(span: com.baba.callvault.services.recording.verdict.Span) =
            com.baba.callvault.services.recording.verdict.Span(span.fromMs - uptimeAtStartMs, span.toMs - uptimeAtStartMs)
        fun spans(list: List<com.baba.callvault.services.recording.verdict.Span>) = if (startKnown) list.map(::rel) else emptyList()
        return com.baba.callvault.services.recording.verdict.CallFacts(
            path = path,
            finish = finish,
            sizeBytes = sizeBytes,
            daemonLost = lost(liveDaemonLoss) && !handoffEnded, handoffEnded = handoffEnded,
            track = levels?.track, retryWindows = levels?.retryWindows.orEmpty(),
            trackLossy = levels?.lossy == true,
            connection = connection,
            muteSpans = spans(guard.muteSpans),
            holdSpans = spans(guard.holdSpans),
            holdUnknownSpans = spans(guard.holdUnknownSpans),
            holdKnownNotHeldAtMs = if (startKnown && guard.holdKnownNotHeldAtMs >= 0L) guard.holdKnownNotHeldAtMs - uptimeAtStartMs else -1L,
            zeroRunSupported = startKnown && !guard.zeroRunUnsupported,
            micBlockedAtMs = guard.micBlockedAtMs.map { if (startKnown) (it - uptimeAtStartMs).coerceAtLeast(0L) else 0L },
            micAllowedAtMs = guard.micAllowedAtMs.map { if (startKnown) (it - uptimeAtStartMs).coerceAtLeast(0L) else 0L },
            readFaultMs = readFaultMs, captureThreadDied = captureThreadDied, helperDeath = helperDeath, helperDiedAtMs = helperDiedAtMs,
            droppedTailMs = droppedTailMs,
            voip = if (appCallMix) com.baba.callvault.services.recording.verdict.VoipFacts(farHeard ?: false) else null,
            noSoundReason = noSoundCause.reason,
            legacyLoudest = levels?.loudest ?: -1,
            legacyMillis = levels?.millis ?: 0L,
            micReads = guard.micReads,
            offsetSource = offsetSource,
            nearChannel = if (appCallMix) 0 else nearChannel,
            nearSource = nearSource,
        )
    }

    /**
     * A call that ended in a zero stretch of at least [CallGuardSampler.MIC_CHECK_FROM_MS] on some channel, with no BLOCKED reading
     * taken yet, wants one Microphone-access read at release (BabApps #432): the toggle may have been switched off in the last
     * seconds, after the sampler's last allowed reading.
     */
    /** Elapsed-realtime of the end of the capture: where a release-time reading is placed, whenever the read actually returns. */
    /**
     * Whether the end-of-call Microphone read should be started AT STOP (BabApps #432, round 6). With a level record: the same rule as
     * [endMicReadWanted]. A late handoff has no record yet at stop, so it reads anyway (one extra shell read); any other path with no
     * record has nothing to read for.
     */
    fun endMicReadWantedAtStop(lateHandoff: Boolean): Boolean = if (levels?.track == null) lateHandoff && !appCallMix else endMicReadWanted()

    fun captureEndElapsedMs(): Long = uptimeAtStartMs + (capturedMs ?: levels?.millis ?: 0L)

    /**
     * A call that ended in a zero stretch of at least [CallGuardSampler.MIC_CHECK_FROM_MS] on some channel, with no BLOCKED reading and
     * NO reading taken since that stretch began, wants one Microphone-access read at release (BabApps #432): the toggle may have been
     * switched off in the last seconds. A tail the sampler already read costs no second dumpsys.
     */
    fun endMicReadWanted(): Boolean {
        val t = levels?.track ?: return false
        if (t.truncated || guard.micBlockedAtMs.isNotEmpty()) return false
        val tailMs = t.trailingAnyZeroWindows().toLong() * com.baba.callvault.services.recording.verdict.CaptureLevelTrack.WINDOW_MS
        if (tailMs < CallGuardSampler.MIC_CHECK_FROM_MS) return false
        return guard.lastMicReadAtMs < captureEndElapsedMs() - tailMs
    }

    /** This snapshot with a reading taken at release, placed at [atMs] (use [captureEndElapsedMs]), elapsed-realtime like the sampler's. */
    fun withEndMicReading(blocked: Boolean, takenAtMs: Long): MixResult =
        if (takenAtMs - captureEndElapsedMs() > MIC_READ_MAX_AGE_AFTER_END_MS) this else withReading(blocked, takenAtMs)

    private fun withReading(blocked: Boolean, takenAtMs: Long): MixResult = copy(
        guard = guard.copy(
            micReads = guard.micReads + 1,
            lastMicReadAtMs = takenAtMs,
            micBlockedAtMs = if (blocked) guard.micBlockedAtMs + takenAtMs else guard.micBlockedAtMs,
            micAllowedAtMs = if (blocked) guard.micAllowedAtMs else guard.micAllowedAtMs + takenAtMs,
        ),
        micBlocked = micBlocked || blocked,
    )

    /** What this call proved, judged by the one verdict. */
    fun verdict(sizeBytes: Long, liveDaemonLoss: Boolean = false): com.baba.callvault.data.health.CallOutcome =
        judged(sizeBytes, liveDaemonLoss).outcome

    /** The facts and what the one verdict made of them: judged once, and handed to every step that needs it. */
    fun judged(sizeBytes: Long, liveDaemonLoss: Boolean = false): JudgedCall {
        val facts = facts(sizeBytes, liveDaemonLoss)
        return JudgedCall(facts, CallVerdict.judge(facts))
    }

    /** The same call with what could only be known after release: the finished file's state, and the connection from the call log. */
    fun resolvedAfterRelease(finish: FinishState, connection: Connection?, levels: CaptureLevels? = null, droppedTailMs: Long = this.droppedTailMs, captureThreadDied: Boolean = this.captureThreadDied): MixResult =
        copy(
            droppedTailMs = droppedTailMs, captureThreadDied = captureThreadDied,
            finish = finish, connection = connection ?: this.connection, callConnected = (connection ?: this.connection) is Connection.Yes,
            levels = levels ?: this.levels,
            offsetSource = if (connection != null) "call-log" else offsetSource,
        )

    fun lost(live: Boolean) = EndSnapshot.pick(daemonLoss, live)
    fun neverStarted(live: Boolean) = EndSnapshot.pick(neverStarted, live)

    /** Only the app-call capture can tell whether the far side was heard; unknown counts as not. */
    val healthFarHeard: Boolean? get() = if (appCallMix) farHeard ?: false else null

    /** What the mute and hold samples say about the call's zero tail; unknown unless it was positively checked. */
    val tailCheck: CaptureSilence.TailCheck
        get() = levels?.let {
            CaptureSilence.tailCheck(
                it, uptimeAtStartMs, guard.mutedOrHeldAtMs, guard.holdUnknownAtMs, guard.holdKnownNotHeldAtMs, !guard.zeroRunUnsupported,
            )
        } ?: CaptureSilence.TailCheck.HOLD_UNKNOWN

    /** The tail was long enough to be part silent but its hold state is unknown, so no verdict was issued (BabApps #416). */
    val partSilentNotJudged: Boolean
        get() = !appCallMix && levels != null && callConnected && levels.loudest > CaptureSilence.SILENCE_PEAK &&
            CaptureSilence.isLongZeroTail(levels) && tailCheck == CaptureSilence.TailCheck.HOLD_UNKNOWN

    /** Review N28: what the carrier capture's own loudness check made of the call. */
    val silence: CaptureSilence.Verdict get() = if (appCallMix) CaptureSilence.Verdict.UNKNOWN else CaptureSilence.judge(
        levels, callConnected,
        tailExplained = tailCheck != CaptureSilence.TailCheck.CLEAR,
    )

    /** True when sound was heard but a stretch of 30 s or more after it was silent (BabApps #416). */
    val healthPartSilent: Boolean get() = silence == CaptureSilence.Verdict.PART_SILENT

    /** The specific cause of a fully silent call, or the plain one. */
    val noSoundCause: NoSoundCause get() = NoSoundCause.of(route, micBlocked, otherRecorders.orEmpty())

    /** False only when the check ran and every channel stayed silent; null when nothing was measured or judged. */
    val healthHeardAnything: Boolean?
        get() = when (silence) {
            CaptureSilence.Verdict.SOUND, CaptureSilence.Verdict.PART_SILENT -> true
            CaptureSilence.Verdict.NOTHING_HEARD -> false
            CaptureSilence.Verdict.UNKNOWN -> null
        }
}
