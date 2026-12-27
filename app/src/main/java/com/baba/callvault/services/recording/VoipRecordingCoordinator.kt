/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import com.baba.callvault.integrations.scrcpy.AudioSettingResolver
import com.baba.callvault.system.updates.UpdateReadyNotice
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.echostart.OpeningFix
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.voip.VoipAnswerSignal
import com.baba.callvault.data.voip.VoipCallApps
import com.baba.callvault.data.settings.DistributionFreeze
import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.services.recording.verdict.AppCallEvidence
import com.baba.callvault.services.recording.verdict.AppCallVerdict
import com.baba.callvault.services.recording.verdict.EndMicRead
import com.baba.callvault.services.recording.verdict.VerdictNotice
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.VoipStartFailure
import com.baba.callvault.server.MicMuteWatch
import com.baba.callvault.system.health.MicPrivacy
import com.baba.callvault.services.recording.verdict.CallVerdict
import com.baba.callvault.services.recording.verdict.Connection
import com.baba.callvault.services.recording.verdict.FinishState
import com.baba.callvault.data.health.Prerequisite
import com.baba.callvault.data.health.everRecorded
import com.baba.callvault.data.health.SetupFingerprint
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.data.transcripts.SpeakerTurnsRepository
import com.baba.callvault.data.health.record
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.server.CaptureRecoveryLog
import com.baba.callvault.server.DaemonSessionOwnership
import com.baba.callvault.server.DaemonStereo
import com.baba.callvault.server.QuietMicStreak
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.MicYield
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.VoipCallFacts
import com.baba.callvault.server.echo.OpeningLine
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.EchoStartLines
import com.baba.callvault.utils.safelog.templates.RecorderLines
import com.baba.callvault.utils.safelog.templates.VoipLines
import com.baba.callvault.utils.safelog.templates.RescueLines
import kotlinx.coroutines.isActive
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.system.storage.WaitingNote
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.system.storage.StagingNote
import java.io.File
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.waveform.WaveformDrawWorker
import com.baba.callvault.transcription.TranscriptionScheduler
import com.baba.callvault.system.storage.StorageRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.DeviceInfo
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.diagnostics.SpeakerTrackLog
import com.baba.callvault.system.diagnostics.ProbePath
import com.baba.callvault.system.storage.CutOffRescueWorker
import com.baba.callvault.system.storage.MinDurationPolicy
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.transcripts.FlagRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.baba.callvault.integrations.adb.BoundedName

/**
 * Turns "a VoIP call started/ended" into a recording, writing into the same folder as carrier
 * recordings so both appear together in the app.
 *
 * Naming differs from the carrier path out of necessity: a VoIP call leaves no call-log entry and
 * exposes no phone number, so there is no contact to resolve. Recordings are therefore named by time
 * and marked `voip`, which is honest about what we know rather than guessing at who was on the call.
 *
 * Kept deliberately small and independent of [AudioRecordingEngine]: that engine is built around a
 * carrier call's metadata (number, direction), none of which exists here. The ignore list can still apply,
 * by the caller's name or number from the call notification, when the user opts in — see
 * [VoipIgnoredCallers] (issue #51).
 */
object VoipRecordingCoordinator {

    /** Position in the saved audio, for marks placed from the ongoing notification. */
    private val clock = RecordingClock()

    /** Kept so the notification can be re-posted with a new count or paused state. */
    private var currentAppLabel: String? = null

    /** Whether the user has paused this recording from the notification. */
    private var paused = false

    /** Whether the recording is being held open across a carrier call. */
    var isSuspendedForCarrierCall = false
        private set
    private const val TAG = "CV:VoipRec"

    /** The most the verdict waits for the end-of-call mic read (started at the stop, so it is normally long done). */
    private const val MIC_JOIN_MS = 8_000L

    /** The start's read of its own finish id (round 5). */
    private const val START_ID_READ_CAP_MS = 2_000L

    /** One finish-line read during the gate's wait (round 2): TIMEOUT MEANING "no answer this poll". */
    private const val FINISH_READ_CAP_MS = 2_000L


    /** One caller-name read from the recorder (the call notification). TIMEOUT MEANING: no name on this attempt. */
    private const val CALLER_READ_CAP_MS = 2_000L

    /** Extra confirm reads the identity job may take in one slot, so a flapping identity cannot loop. */
    private const val MAX_CONFIRM_READS = 2

    /** How far into an app call the route and mixer latencies are read: past setup, well before the end. */
    private const val ROUTE_REPORT_DELAY_MS = 5_000L

    /** Dump lines folded into one log line; keeps each log line readable and under the logger's limits. */
    private const val ROUTING_LINES_PER_LOG_LINE = 25

    @Volatile private var recording = false

    /** Watches the recorder binder the running recording started on, so its death mid-call is known (C32). */
    @Volatile private var startBinderWatch: VoipDaemonContinuity.StartBinderWatch? = null

    /** How long a ring that is not yet answered is given to turn into the answer that started this call. */
    private const val RING_ANSWER_WAIT_MS = VoipDirection.RING_ANSWER_WAIT_MS

    /** When the detector saw this call begin (elapsedRealtime), for reading the ring memory as of then (C20). */
    @Volatile private var callDetectedAt = 0L

    /** The app on this call, once known, so its end can be noted in the ring memory (C20). */
    @Volatile private var currentCallPackage: String? = null

    /** The running recording was started from the call-voice audio, not the mode (BabApps item 108). */
    @Volatile private var startedViaNormalMode = false

    /** The running recording was started by a recorder that connected after the call began (BabApps #500): its far side must be proven. */
    @Volatile private var startedLate = false

    /** "Start when they answer" was on for a normal-mode call that therefore could not be held (audit #8). */
    @Volatile private var normalModeAnswerWanted = false

    /** True while a VoIP recording is running, so the UI can say so. */
    val isRecording: Boolean get() = recording
    @Volatile private var pending: SafHelper.SafResult? = null
    /** A caller learned after the recording started; goes into the name at publish. See [VoipLateCaller]. */
    @Volatile private var lateCaller: String? = null
    private var lateCallerJob: Job? = null
    /**
     * The identity job's label (G03-A, M5): the last CONFIRMED app, else null to keep the start's; goes into the name at
     * publish, replacing the start's app.
     */
    @Volatile private var lateAppLabel: String? = null
    /** The identity job of the running recording (3, 8 and 20 s in): relabel, or a late discard by its strict rule. */
    private var lateAppJob: Job? = null

    /** The running recording's identity job, for its fallback label at publish (L: the old-recorder window). */
    @Volatile private var identityJob: VoipIdentityJob? = null

    /** The detector's episode id of the running recording, for its lines. */
    @Volatile private var currentEpisode = 0

    /** "Start when they answer": the poll that holds the encode until the app's call timer runs. */
    private var answerHoldJob: Job? = null
    /** True while the encode is held for the answer; the user's own pause is [paused]. */
    @Volatile private var heldForAnswer = false

    /**
     * The ring listener saw this call's ringing picked up (read by [readDirection] before it consumes the
     * answer), an answer for [holdUntilAnswered] that does not depend on the notification the host reads (C49).
     */
    private val answeredByRing = java.util.concurrent.atomic.AtomicBoolean(false)

    /** [answeredByRing] as something the hold loop waits on, so a ring answer releases within one loop turn (G03 §5.2, N2-060). */
    private val ringAnswerSignal = RingAnswerSignal()
    @Volatile private var codecMime: String = "audio/ogg"

    /**
     * Set when the recording turned out, during the call, not to be wanted: the caller is on the ignore list
     * (#51) or the app is switched off. Its outcome line says which (N8), with [discardLateApp] (G03-A).
     */
    @Volatile private var discardLate: VoipOutcome.Reason? = null
    @Volatile private var discardLateApp: String? = null

    /** The finish id the recorder gave this app call's capture at its start; null when it could not be read (an older recorder). */
    @Volatile private var voipStartFinishId: Long? = null


    /** True while an orphan check for a start runs off the main thread; a repeat start signal waits for it. */
    @Volatile private var orphanCheckInFlight = false

    /** Counts call ends, so a start continued after an orphan check knows whether its call already ended. */
    @Volatile private var callEnds = 0

    /** [callEnds] now, for a start decided off the main thread to check under the lock that its call has not ended (M2). */
    internal val callEndCount: Int get() = callEnds

    /** Starts that found the recorder not connected, settled when their call ends (review N18). Keyed by [callEnds]. */
    private val notReadyMiss = VoipNotReadyMiss()

    /** Told when a start that went through an orphan check has finished, so the detector can update its state. */
    @Volatile var onDeferredStartFinished: (() -> Unit)? = null

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /**
     * Settles a recorder session nobody here owns on a background thread, then continues this start on the main
     * thread (review C2 second pass: never block the main thread on a stop). Every step and its duration goes to
     * the always-on log.
     */
    private fun settleOrphanThenStart(context: Context, manual: Boolean, viaNormalMode: Boolean, detectedAt: Long?, start: StartRequest?) {
        orphanCheckInFlight = true
        val endsAtStart = callEnds
        val app = context.applicationContext
        val t0 = android.os.SystemClock.elapsedRealtime()
        Thread {
            val outcome = runCatching { OrphanRecorderSession.resolve(app, SettleTrigger.APP_CALL_START) }
                .onFailure { AppLogger.e(TAG, "Orphan check at an app-call start failed: ${it.message}", it) }
                .getOrNull()
            val verdict = outcome?.let { OrphanSessionPolicy.forStart(it.action, it.stillRecording, trigger = SettleTrigger.APP_CALL_START) }
                ?: OrphanSessionPolicy.StartVerdict.FAIL_BUSY
            val tookMs = android.os.SystemClock.elapsedRealtime() - t0
            kotlin.run {
                val line: SafeLine = SafeLine.of(VoipLines.CO_SESSION_CHECK, outcome?.let { Arg.code(it.action) } ?: Arg.line(SafeLine.of(CallLines.WORD_NULL)), Arg.code(verdict), Arg.ms(tookMs))
                CallEndLog.record(app, line)
            }
            mainHandler.post {
                orphanCheckInFlight = false
                when {
                    callEnds != endsAtStart -> {
                        AppLogger.i(TAG, "The app call ended while its start waited for the orphan check; not starting")
                        logOutcome(app, VoipOutcome.Reason.ENDED_DURING_START_CHECK)
                    }
                    verdict == OrphanSessionPolicy.StartVerdict.ADOPT -> {
                        CallEndLog.record(app, SafeLine.of(VoipLines.CO_ADOPT_KEEP))
                        AppLogger.i(TAG, "Not starting a second recording: the recorder is already recording this app call for the killed CallVault")
                    }
                    else -> {
                        if (verdict != OrphanSessionPolicy.StartVerdict.START) {
                            CallEndLog.record(app, SafeLine.of(VoipLines.CO_STILL_BUSY, Arg.code(verdict)))
                        }
                        // FAIL_BUSY continues too: the recorder refuses it and the existing missed-app-call notice says so.
                        runCatching { onCallStartedThenLog(app, manual, viaNormalMode, orphanSettled = true, callDetectedAt = detectedAt, start = start) }
                            .onFailure { AppLogger.w(TAG, "VoIP start after the orphan check failed: ${it.message}") }
                    }
                }
                runCatching { onDeferredStartFinished?.invoke() }
            }
        }.apply { isDaemon = true; name = "cv-voip-orphan-check" }.start()
    }

    /**
     * Ends the app-call recording on a background thread (C1: a phone call was answered). The claim is marked as
     * being released at once, on the caller's thread, so the phone call's start waits for this stop instead of
     * failing on a busy recorder.
     */
    fun endInBackground(context: Context, endSeenAtMs: Long? = null) {
        if (!recording) {
            // Not recording here, but a start that found no recorder still needs its end (N18). Only the record is
            // taken here; the check itself (a binder call, a folder listing, the library) runs off this thread, so it
            // can never delay the phone call's own start.
            takeNotReadyAtEnd(context)
            return
        }
        DaemonSessionOwnership.beginRelease(this)
        val app = context.applicationContext
        Thread {
            val t0 = android.os.SystemClock.elapsedRealtime()
            runCatching { onCallEnded(app, endSeenAtMs = endSeenAtMs, endedForPhoneCall = true) }.onFailure { AppLogger.w(TAG, "VoIP stop failed: ${it.message}") }
            AppLogger.i(TAG, "App-call recording ended for the phone call in ${android.os.SystemClock.elapsedRealtime() - t0}ms")
            // Whatever happened, the phone call's start must not wait on a claim nobody will give back.
            DaemonSessionOwnership.release(this)
        }.apply { isDaemon = true; name = "cv-voip-end-for-call" }.start()
    }

    /**
     * [onCallStarted], then the recorder start's own words it collected under the lock are typed and logged (review M2: no parsing or
     * formatting work inside the start lock).
     */
    internal fun onCallStartedThenLog(
        context: Context,
        manual: Boolean = false,
        viaNormalMode: Boolean = false,
        orphanSettled: Boolean = false,
        callDetectedAt: Long? = null,
        start: StartRequest? = null,
    ): StartResult {
        try {
            return onCallStarted(context, manual, viaNormalMode, orphanSettled, callDetectedAt, start)
        } finally {
            val words = synchronized(recorderWordsLock) { recorderWords.toList().also { recorderWords.clear() } }
            words.forEach { CallEndLog.record(context, SafeLine.of(VoipLines.CO_RECORDER_SAID, Arg.line(it))) }
        }
    }

    private val recorderWordsLock = Any()

    /** The recorder start's own typed lines, kept under the start lock and said after it (nothing is formatted or parsed under the lock). */
    private val recorderWords = ArrayList<SafeLine>(2)

    /**
     * Opens the capture for an app call whose start was decided on the start worker (G03-A, BabApps #255 / #450): the
     * identity read, the skip confirmation and "Ask me" all ran before this, off the main thread and outside this lock.
     * Nothing here reads the call's identity, its caller or the ignore list; it checks under the lock that the episode is
     * still live, then acts.
     *
     * @param manual the user pressed Record (the "Ask me" prompt). An explicit ask outranks the ignore
     *   list, as it does for phone calls, and the per-app exclusion (N2-008); the identity job never discards it.
     * @param start the worker's decision; null only for a start that has no identity read (UNKNOWN: recorded, unnamed).
     */
    @Synchronized
    internal fun onCallStarted(
        context: Context,
        manual: Boolean = false,
        viaNormalMode: Boolean = false,
        orphanSettled: Boolean = false,
        callDetectedAt: Long? = null,
        start: StartRequest? = null,
    ): StartResult {
        if (recording) return StartResult.NOT_STARTED
        if (orphanCheckInFlight) return StartResult.NOT_STARTED
        // M2: the read ran outside this lock; the call may have ended meanwhile. Checked here, under the lock, before acting.
        if (start != null && (callEnds != start.endsAtPost || !start.isLive())) {
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_ENDED_WHILE_DECIDED, Arg.seq(start.episode), startTriggerArg(start.trigger)))
            logOutcome(context, VoipOutcome.Reason.ENDED_BEFORE_START)
            return StartResult.NOT_STARTED
        }
        if (start?.deferForDip?.invoke() == true) return StartResult.DEFERRED
        // The alert budget's key for this call (W3-G12 §4.1); replaces one a crash left. Every return that does not start a recording
        // drops it again (nothing else would end it: a stale key would make every later free-space or folder alert silent).
        val key = CallKeys.begin(NoticeRoute.APP)
        var accepted = false
        try {
        // A not-ready record of an earlier call whose end never came must never decide this one (N18).
        val notReadyEnv = NotReadyEnv(context.applicationContext)
        notReadyMiss.forgetOtherCalls(callEnds, notReadyEnv)
        val prefs = AppPreferences(context)
        // The master switch sits above the per-type VoIP setting: paused/stopped records nothing.
        val recordingState = prefs.getRecordingState()
        if (!recordingState.isRecordingAllowed) {
            AppLogger.i(TAG, "Master recording switch is $recordingState — not recording this VoIP call.")
            logOutcome(context, VoipOutcome.Reason.MASTER_SWITCH_OFF)
            notReadyMiss.clear(VoipNotReadyMiss.ClearReason.MASTER_SWITCH_OFF, notReadyEnv)
            return StartResult.NOT_STARTED
        }
        if (!prefs.isVoipRecordingEnabled()) {
            // Always on (G12-A1, design §2.3): this refusal used to leave nothing.
            logOutcome(context, VoipOutcome.Reason.VOIP_SWITCHED_OFF)
            notReadyMiss.clear(VoipNotReadyMiss.ClearReason.VOIP_SWITCHED_OFF, notReadyEnv)
            return StartResult.NOT_STARTED
        }

        val service = RecorderConnection.service
        if (service == null) {
            // Nothing can be started for THIS call (a late start cannot capture it), but whether it went
            // unrecorded is only known at its end (review N18): a CallVault restarted into a call gets here before its
            // recorder connection is back, while the recorder is still recording the call for the killed process.
            notReadyMiss.onNotReadyStart(callEnds, notReadyEnv)
            VoipNotReadyMiss.heartbeat = { notReadyMiss.sample(notReadyEnv) } // BabApps #554 C1: sampled by the endprobe heartbeat
            VoipArmState.onReceiverTold(android.os.SystemClock.elapsedRealtime())   // #469: this miss is reported by its own check at the end
            AppLogger.w(TAG, "VoIP call detected but the daemon is not connected — not recording; a miss is decided at the call's end")
            logOutcome(context, VoipOutcome.Reason.RECORDER_NOT_CONNECTED)
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_NOT_CONNECTED))
            return StartResult.NOT_CONNECTED
        }
        // From here this start has a recorder: it records, or says itself why not (a refusal, no folder, a switched-off
        // app, an ignored caller). An earlier not-ready start of the same call no longer stands. A recorder-reconnect
        // re-entry (§2.5) keeps it until the capture opens: a refusal there posts no notice, and the not-ready record reports
        // the call once at its end (one message per call).
        val reentry = start?.trigger == VoipStartEffects.TRIGGER_RECONNECT
        val ownNotice = start == null || start.trigger !in NO_NOTICE_TRIGGERS
        if (!reentry) notReadyMiss.clear(VoipNotReadyMiss.ClearReason.RECORDER_CONNECTED, notReadyEnv)

        // vivo only: turn its audioserver's verbose logging on BEFORE the call opens, so vivo writes its own
        // record-silencing decision for THIS call (voip_audio_log reads it at the end). Re-armed every call,
        // which is the reboot auto-heal — the tag is volatile, so a post-reboot call sets it again; the reply
        // says whether it had survived. A log tag only; no audio behaviour changes, and nothing runs off vivo.
        if (DeviceInfo.isVivo()) {
            runCatching { service.diagnosticDump("vivo_verbose_arm", null) }
                .getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { AppLogger.i(TAG, "vivo verbose logging armed for this call: $it") }
        }

        val codec = AudioSettingResolver.codec(prefs.getAudioCodec()).value
        val bitRate = prefs.getAudioBitRate().takeIf { it > 0 } ?: codec.defaultBitRate
        // G03-A (#450): the app is the worker's identity verdict: the CONFIRMED app, else the call-voice capture owner
        // (DISAGREE, CAPTURE_ONLY); never the mode owner or a player alone. The per-app exclusion was applied there, by
        // two agreeing reads with nothing captured in between (N2), so nothing is created here for a skipped app. The caller
        // is read after the capture opens (#255): it never delays the capture, and the file is only named at publish.
        val verdict = start?.verdict ?: CallAppIdentity.UNKNOWN_VERDICT
        val callPackage = verdict.identity.label?.pkg
        val appLabel = callPackage?.let { VoipAppLabels.labelFor(context, it) }
        val caller: String? = null

        val folderUri = prefs.getRecordingFolderUri()
        val folderUsable = SafHelper.isFolderValid(context, folderUri)
        // Review N5: a call whose folder is not usable is kept in CallVault's own storage and saved later. Only when
        // that cannot take it either (its cap or the phone's space is reached) is the call refused, as before.
        if (!folderUsable && !WaitingRecordings.canAccept(context)) {
            // User-owned and permanent until they fix it: every call goes the same way until then.
            if (reentry) notReadyMiss.clear(VoipNotReadyMiss.ClearReason.MISSING_FOLDER_REPORTED, notReadyEnv)
            reportMissedIfReal(context, R.string.voip_missed_no_folder, Prerequisite.RECORDING_FOLDER)
            AppLogger.e(TAG, "VoIP call detected but the recording folder is missing/unwritable")
            logOutcome(context, VoipOutcome.Reason.NO_FOLDER)
            return StartResult.NOT_STARTED
        }

        // Review C2: a session the recorder still runs for a CallVault the phone killed. One whose call is over is
        // stopped (and rescued under its own name) so this call can start; one that may be this very call, picked
        // up again after the restart (Q25), is that call's recording: nothing new starts and nothing is "missed".
        // Settled OFF the main thread (a stop can take seconds), then this start continues from the main thread.
        // The cheap check below is one binder call; the usual call (nothing to settle) never leaves this thread.
        if (!orphanSettled && OrphanRecorderSession.needsSettling()) {
            settleOrphanThenStart(context, manual, viaNormalMode, callDetectedAt, start)
            return StartResult.DEFERRED
        }
        if (!orphanSettled && DaemonSessionOwnership.isOwnedHere &&
            runCatching { service.isRecording() }.getOrDefault(false)
        ) {
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_BUSY_OWN_OTHER))
        }

        val fileName = buildFileName(codec, appLabel, caller)

        // A usable folder takes exactly today's path; otherwise the call is kept to be saved later (review N5).
        val saf = WaitingRecordings.chooseOutput(
            folderUsable,
            inFolder = { folderUri?.let { SafHelper.createAudioFile(context, it, fileName, codec.mimeType) } },
            waiting = {
                val why = if (folderUsable) SafeLine.of(RescueLines.WAITING_WHY_FILE) else WaitingRecordings.folderWhy(SafHelper.folderProblemLine(context, folderUri))
                WaitingRecordings.create(context, folderUri, fileName, codec.mimeType, why, kind = WaitingRecordings.Kind.APP_CALL)
            },
        )
        if (saf == null) {
            if (reentry) notReadyMiss.clear(VoipNotReadyMiss.ClearReason.FILE_NOT_CREATED_REPORTED, notReadyEnv)
            reportMissedIfReal(context, R.string.voip_missed_no_folder, Prerequisite.RECORDING_FOLDER)
            AppLogger.e(TAG, "Could not create the VoIP output file")
            logOutcome(context, VoipOutcome.Reason.FILE_NOT_CREATED)
            return StartResult.NOT_STARTED
        }

        // Ours from before the start is sent, so no orphan check can take it for a leftover (C2); and the file it
        // writes is remembered across a kill, so a later check knows this session's start exactly.
        // Kotlin LOW: an abandoned retry (or a call that ended meanwhile) opens nothing; checked right before the binder start.
        if (start != null && (callEnds != start.endsAtPost || !start.isLive())) {
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_NOT_LIVE_BEFORE_OPEN, Arg.seq(start.episode), startTriggerArg(start.trigger)))
            discardStarted(context, saf, VoipOutcome.Reason.ENDED_BEFORE_START, null, "the app call that ended before its capture opened")
            return StartResult.NOT_STARTED
        }
        if (start?.deferForDip?.invoke() == true) {
            discardOutput(context, saf, "the unopened app call during a mode dip")
            return StartResult.DEFERRED
        }
        // Which start attempt this is, so a refusal reason is read only for our own (Kotlin M1). Null from an older recorder.
        val attempt = com.baba.callvault.server.StartRefusals.nextAttempt(readRecorderFact(service, com.baba.callvault.server.StartRefusals.ATTEMPT_KEY))
        DaemonSessionOwnership.claim(this)
        OrphanRecorderSession.noteSessionStarted(context, saf.stagingFile, isAppCall = true)
        val startCall = runCatching {
            DaemonStereo.request(service, prefs.getRecordStereo()) { AppLogger.w(TAG, it) }
            com.baba.callvault.server.RecorderStart.voip(service, codec.cliKey, bitRate, saf.descriptor, saf.journalFd) {
                // The recorder start's own typed lines (journal off, the API level read, the #561 journal ladder): said after the lock.
                synchronized(recorderWordsLock) { recorderWords.add(it) }
            }
        }.onFailure { AppLogger.e(TAG, "startVoipRecording threw: ${it.message}", it) }
        val started = startCall.getOrDefault(false)

        if (!started) {
            DaemonSessionOwnership.release(this)
            OrphanRecorderSession.noteSessionEnded(context, saf.stagingFile)
            // G03 §5.1 (in A since r2, A1-1): the recorder's LateStartCheck refuses a start whose every call-voice track predates
            // its arm, which would capture the near side only. Its reason is in the diagnostics slot, read right here, bounded.
            // TIMEOUT MEANING: no reason known, so the generic refusal below. An older recorder never sends it.
            if (com.baba.callvault.server.StartRefusals.isTooLateFor(readRecorderFact(service, com.baba.callvault.server.StartRefusals.REFUSAL_KEY), attempt)) {
                CallEndLog.record(
                    context,
                    SafeLine.of(
                        VoipLines.CO_REFUSED_TOO_LATE, Arg.seq(start?.episode ?: 0), startTriggerArg(start?.trigger ?: VoipStartEffects.TRIGGER_START),
                        Arg.line(SafeLine.of(if (ownNotice) CallLines.WORD_EMPTY else VoipLines.CO_NO_OWN_NOTICE)),
                    ),
                )
                if (ownNotice) reportMissedIfReal(context, R.string.voip_missed_too_late, null)
                discardStarted(context, saf, VoipOutcome.Reason.STARTED_TOO_LATE, null, "the too-late app call", app = callPackage)
                return StartResult.TOO_LATE
            }
            // Most likely the policy was not armed before the call — nothing can be captured now, so
            // remove the empty file rather than leaving a 0-byte recording in the user's folder.
            if (ownNotice) reportMissedIfReal(context, R.string.voip_missed_not_ready, null)
            AppLogger.e(TAG, "VoIP recording refused by the daemon; discarding the empty file")
            // Nothing in the user's folder yet: the destination is not created until a recording has actually
            // been made. Only the staging file exists, and it holds nothing.
            // #561: a start that failed in the binder is not a refusal; its outcome says so.
            discardStarted(context, saf, VoipOutcome.failedStartReason(startCall.exceptionOrNull()), null, "the refused app call")
            return StartResult.REFUSED
        }

        recording = true; A11yCallWatch.start(context) // #522: tell the recorder when accessibility settings change during the call
        VoipArmState.onRecording(android.os.SystemClock.elapsedRealtime())   // #469: the app-call recorder took the call
        if (reentry) notReadyMiss.clear(VoipNotReadyMiss.ClearReason.RECONNECT_START_RECORDED, notReadyEnv)
        // This capture's own finish id, said by the recorder when it accepted the start (B1-2): only that line is this call's end.
        // Bounded (round 5). TIMEOUT MEANING (round 6, R5-3): no id; the end then reads its line by the "newer than last" rule and
        // still waits while it says UNFINALISED, so an unread id never switches the finish gate off.
        val idRead = com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.VOIP_START_ID, START_ID_READ_CAP_MS) { com.baba.callvault.server.RecorderDiagnostics.read(service, context.applicationInfo?.sourceDir)?.plain ?: "" }
            as? com.baba.callvault.integrations.adb.BoundedResult.Done
        voipStartFinishId = RecorderFinish.startedId(idRead?.value)
        // C32: the binder this recording started on is watched for its death (a relaunched recorder is another binder).
        startBinderWatch?.close()
        startBinderWatch = runCatching {
            VoipDaemonContinuity.StartBinderWatch(service.asBinder(), android.os.SystemClock.elapsedRealtime()) {
                android.os.SystemClock.elapsedRealtime()
            }
        }.onFailure {
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_NO_DEATH_WATCH_READ, Arg.failure(it)))
        }.getOrNull()?.also { w ->
            AppLogger.i(TAG, "Recorder death watch linked=${w.linked}")
            w.linkError?.let {
                CallEndLog.record(context, SafeLine.of(VoipLines.CO_NO_DEATH_WATCH_LINK, Arg.failure(it)))
            }
        }
        startedViaNormalMode = viaNormalMode
        startedLate = VoipStartRecovery.isLateStart(start?.episode, VoipArmState.snapshot().callDetectedAtMs)
        if (startedLate) CallEndLog.record(context, SafeLine.of(VoipLines.CO_LATE_START_NEEDS_FAR_PROOF, Arg.seq(start?.episode ?: 0)))
        normalModeAnswerWanted = viaNormalMode && callPackage != null && prefs.isRecordFromAnswerEnabled()
        pending = saf
        // The rescue must never take this file for an abandoned one while the call goes on (C12): a pause stops
        // its writes, and a LINE call (item 108) shows no call mode. Released when the call's end is done with it.
        LiveStagingFiles.register(saf.stagingFile)
        codecMime = codec.mimeType
        // A timeline and a mark buffer for this call, then the controls. Before this an app call
        // could be recorded from start to finish with nothing to stop it and nothing to mark.
        clock.start()
        PendingFlags.beginCall()
        currentAppLabel = appLabel
        paused = false
        isSuspendedForCarrierCall = false
        VoipRecordingNotification.show(context, appLabel)
        // The capture had to open now; what waits for the pickup is the encode. See VoipAnswerHold.
        // Not a normal-mode call (BabApps item 108, review C31 rework): its notice gives no proven answer signal,
        // and a hold on an unproven signal can lose an answered call. Said in the always-on log when it applies.
        val answerPlan = VoipAnswerHold.plan(context, prefs.isRecordFromAnswerEnabled(), callPackage, viaNormalMode)
        val holdApplies = answerPlan == VoipAnswerHold.Plan.HOLD
        // The same "Recording started" toast and vibration a phone call gets; both follow their settings. Not while
        // held for the answer (N17): the hold says it when it releases, and an unanswered call never says it.
        if (!holdApplies) RecordingNotificationHelper(context).showRecordingStarted()
        AppLogger.i(TAG, "VoIP recording started -> $fileName")
        com.baba.callvault.system.storage.FreeSpaceMonitor.checkAsync(context, logLine = true)
        CallEndLog.record(
            context,
            CallEndLog.capturePath(
                "VoIP (daemon startVoipRecording)",
                runCatching { prefs.getPrivilegedMode().name }.getOrDefault("?"),
                "voip", codec.cliKey,
            ),
        )
        // C108: how long the work before the capture took (measured, so the change can be judged on real phones).
        kotlin.run {
            val line: SafeLine = VoipStartTiming.safeLine(start?.readMs ?: 0L, start?.confirmMs ?: 0L)
            CallEndLog.record(context, line)
        }
        lateCaller = null
        lateCallerJob?.cancel()
        lateAppLabel = null
        lateAppJob?.cancel()
        currentEpisode = start?.episode ?: 0
        discardLate = null
        discardLateApp = null
        // The notification is the only place the caller's name exists, read now that the capture is open (#255) and again
        // a few times into the call; the file is only published at the end, so a late answer still names it. The first
        // read's ignore check is the start's (IGNORED_AT_START), off the main thread (N2-032).
        if (callPackage != null) lateCallerJob = askAgainForCaller(context, callPackage, manual, firstIsStart = true)
        // The identity job (H2): Telegram's call audio appears about 2.5 s after the mode flips, and a start read can be
        // DISAGREE or CAPTURE_ONLY; later reads name the file, and only its strict rule can discard (never a manual start).
        lateAppJob = runIdentityJob(context, verdict, manual, viaNormalMode)
        noteSeen(context, VoipCallApps.seenCandidate(viaNormalMode, verdict.identity.kind == CallAppIdentity.Kind.CONFIRMED, callPackage))
        routeJob?.cancel()
        routeJob = reportAudioRoute(context, callPackage)
        answerHoldJob?.cancel()
        heldForAnswer = false
        directionJob?.cancel()
        direction.set(null)
        answeredByRing.set(false)
        ringAnswerSignal.reset()
        this.callDetectedAt = callDetectedAt ?: android.os.SystemClock.elapsedRealtime()
        currentCallPackage = callPackage
        directionJob = if (callPackage != null) readDirection(callPackage) else null
        if (holdApplies) {
            answerHoldJob = holdUntilAnswered(context, callPackage!!)
        } else if (viaNormalMode && prefs.isRecordFromAnswerEnabled()) {
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_HOLD_NOT_HELD_NORMAL))
            // Unproven: recorded from the ring, and watched (no hold, no release) for the proof that lets the next call be held.
            if (answerPlan == VoipAnswerHold.Plan.LEARN) {
                answerHoldJob = learnAnswerSignal(context, callPackage!!)
            }
        }
        accepted = true
        appCallKey = key
        return StartResult.STARTED
        } finally { // (the try body keeps the function's indent so this change stays reviewable)
            if (!accepted) CallKeys.end(NoticeRoute.APP, key)
        }
    }

    /** The key of the app call now recording, so its end can drop exactly that key. */
    @Volatile private var appCallKey: Long? = null

    /** The route/latency report of the call in flight — see [reportAudioRoute]. */
    private var routeJob: Job? = null

    /** One IO launch for every short job here: the same `CoroutineScope(Dispatchers.IO).launch` each site used, written once. */
    private fun ioLaunch(block: suspend CoroutineScope.() -> Unit): Job = CoroutineScope(Dispatchers.IO).launch(block = block)

    /**
     * Writes, a few seconds into the call, what the capture's sync ledger cannot see from inside the
     * host: where the far party is being played (earpiece, speaker, Bluetooth — a Bluetooth route
     * adds output latency the far-party tap sits ahead of), the mixer threads' latencies, and the
     * calling app's version. Issue #41 is read from these lines together with the host's
     * `VoIP sync` lines. Diagnostics only; nothing here may touch the recording.
     */
    private fun reportAudioRoute(context: Context, callPackage: String?): Job = ioLaunch {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val appVersion = callPackage?.let { pkg ->
                runCatching { context.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull()
            }
            AppLogger.i(TAG, "App-call route at start: ${describeRoute(am)} app=$callPackage/$appVersion")
        }.onFailure { AppLogger.d(TAG, "route report failed: ${it.message}") }
        delay(ROUTE_REPORT_DELAY_MS)
        if (!recording) return@ioLaunch
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            AppLogger.i(TAG, "App-call route at ${ROUTE_REPORT_DELAY_MS / 1000}s: ${describeRoute(am)}")
            // BabApps #545 S1-H5: these four recorder dumps feed only the debug log, so they are taken only while it is on (the always-on summary lines do not use them).
            val debugLoggingOn = AppPreferences(context).isLoggingEnabled()
            RouteDiagnosticDumps.take(debugLoggingOn, { key -> RecorderConnection.service?.diagnosticDump(key, null) }, { AppLogger.i(TAG, it) }, ROUTING_LINES_PER_LOG_LINE)
        }.onFailure { AppLogger.d(TAG, "route report failed: ${it.message}") }
    }

    private fun describeRoute(am: AudioManager): String {
        val comm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.communicationDevice?.let { "${deviceTypeName(it.type)}:${it.productName}" } ?: "none"
        } else "n/a"
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type != AudioDeviceInfo.TYPE_TELEPHONY }
            .joinToString(",") { deviceTypeName(it.type) }
        @Suppress("DEPRECATION")
        return "mode=${am.mode} commDevice=$comm speakerphone=${am.isSpeakerphoneOn} sco=${am.isBluetoothScoOn} " +
            "a2dp=${am.isBluetoothA2dpOn} outputs=[$outputs]"
    }

    private fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt-sco"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bt-a2dp"
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "bt-le"
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
        else -> "type$type"
    }

    /** The call's direction once the calling app's notification proved it (BabApps item 113); null = unknown. */
    private val direction = java.util.concurrent.atomic.AtomicReference<RecordingDirection?>(null)
    private var directionJob: Job? = null

    /**
     * Reads the calling app's notification ONCE at the start of the call and keeps the first result;
     * see [VoipDirection]. Never depends on "record from answer": the direction is wanted either way.
     * Logs, always on and with no names or numbers, what the app's notification looked like at the
     * first read and again at the first answered read, so real calls show what each app does.
     */
    private fun readDirection(callPackage: String): Job = ioLaunch {
        val startedAt = System.currentTimeMillis()
        // What the ring listener heard BEFORE the pickup, asked once and at once: an incoming call's
        // ringing notification is gone by the time the audio mode flips. A recording that starts late into its
        // call (an "Ask me" tap) reads it as of the call's start instead (C20): by now it has forgotten.
        val detectedAt = callDetectedAt
        val late = android.os.SystemClock.elapsedRealtime() - detectedAt > RING_ANSWER_WAIT_MS
        var ring = VoipRingMemory.verdict(
            callPackage,
            if (late) VoipDirection.ringEvidenceAt(detectedAt) else android.os.SystemClock.elapsedRealtime(),
        )
        val ringAtStart = ring
        val listening = VoipRingMemory.listenerConnected
        val absence = VoipDirection.absenceMeansOutgoing(
            alwaysNotified = com.baba.callvault.server.VoipCallerName.isTelegramClient(callPackage),
            listenerConnectedSince = VoipRingMemory.listenerConnectedSince,
            callDetectedAt = detectedAt,
            lastRecordingEndedAt = VoipRingMemory.lastRecordingEndedAt(callPackage),
        )
        // The audio mode can flip a few milliseconds BEFORE the app's notification is rewritten as
        // ongoing (measured: 32 ms, WhatsApp incoming, 2026-11-17), so a ring that is still unanswered
        // gets a moment to turn into an answer. Never longer than 3 s, and never "outgoing" meanwhile.
        var waited = 0L
        while (!late && ring == VoipRingMemory.Verdict.UNRESOLVED_RING && waited < RING_ANSWER_WAIT_MS && isActive && recording) {
            delay(100)
            waited += 100
            ring = VoipRingMemory.verdict(callPackage, android.os.SystemClock.elapsedRealtime())
        }
        if (ring == VoipRingMemory.Verdict.ANSWERED_RING) {
            if (isActive && recording) { answeredByRing.set(true); ringAnswerSignal.complete() }
            VoipRingMemory.consume(callPackage)
        }
        // An app measured to post its incoming notice for every incoming call (Telegram) needs no
        // notification facts: "listener connected, no ring heard" is its outgoing signal, when that absence means
        // anything for THIS recording (C20: watched since before the ring, not a split call's second file).
        VoipDirection.decide(null, ring, listening, absence)?.let {
            if (isActive && recording && direction.compareAndSet(null, it)) refreshStagingNoteName()
        }
        AppLogger.i(
            TAG,
            "App-call direction ring memory ($callPackage): ring=${ringAtStart.name.lowercase()}" +
                (if (ring != ringAtStart) " then ${ring.name.lowercase()} after ${waited}ms" else "") +
                " listenerConnected=$listening absenceMeansOutgoing=$absence late=$late -> ${direction.get()?.token ?: "not decided yet"}"
        )
        while (isActive && recording) {
            val service = RecorderConnection.service ?: return@ioLaunch
            val line = try {
                service.voipCallFacts(callPackage)
            } catch (e: Throwable) {
                AppLogger.i(TAG, "App-call direction: the host cannot read call notifications (older daemon?): ${e.javaClass.simpleName}")
                return@ioLaunch
            }
            val facts = VoipCallFacts.parse(line)
            val elapsed = System.currentTimeMillis() - startedAt
            if (facts != null) {
                // The first read is the only one that matters, so it is the last (C128): the direction never changes after
                // it, and reading again cost a recorder dump every 500 ms for a minute. An answer is logged by the ring listener.
                val decided = VoipDirection.decide(facts, ring, listening, absence)
                if (isActive && recording && direction.compareAndSet(null, decided)) refreshStagingNoteName()
                AppLogger.i(
                    TAG,
                    "App-call direction at the first read ($callPackage, ${elapsed}ms in): ${facts.describe()} " +
                        "-> ${direction.get()?.token ?: "unknown"}"
                )
                return@ioLaunch
            }
            if (!VoipDirection.readAgain(hasFirstRead = false, elapsedMs = elapsed)) {
                AppLogger.i(TAG, "App-call direction: $callPackage has no call-like notification (no call category, CallStyle type or timer flag) after ${elapsed}ms; direction ${direction.get()?.token ?: "unknown"}")
                return@ioLaunch
            }
            delay(VoipAnswerHold.POLL_MS)
        }
    }

    /**
     * Review N16: the note beside the staged file holds the name known at the start. Direction, a late app and a late
     * caller are learned afterwards, so each is written into the note too; a rescue after the app was killed then names
     * the file as a normal finish would. Called only after the capture is running (from the direction and late-lookup jobs, never the start path), and never able to
     * affect it: a failure is only logged (the rescue then uses the start-time name, as before).
     */
    private val stagingNoteLock = Any()

    private fun refreshStagingNoteName() {
        val saf = pending ?: return
        val staged = saf.stagingFile ?: return
        val startName = saf.fileName ?: return
        if (saf.waiting) return
        // The name is worked out inside the lock, from everything known by then, so two quick updates cannot
        // land out of order and drop what the earlier one added. One tiny file write.
        runCatching {
            synchronized(stagingNoteLock) {
                // Only for the recording this refresh belongs to: one that already finished must not get its note back.
                pending === saf && StagingNote.updateFileName(
                    staged,
                    VoipLateCaller.finalName(startName, lateAppLabel, lateCaller, VoipDirection.nameToken(direction.get())),
                    durable = false, // in-call: no fsync on the call path (G16 H2)
                )
            }
        }
            .onSuccess { if (!it) AppLogger.d(TAG, "Staging note for ${staged.name} not updated (no note, or the recording already ended)") }
            .onFailure { AppLogger.w(TAG, "Could not update the staging note name for ${staged.name}: ${it.message}") }
    }

    /**
     * One bounded poll of the recorder's answer for [callPackage] (G03 §5.2, N2-060). TIMEOUT MEANING: UNKNOWN, which the hold loop
     * releases on (never "still ringing"). No recorder connected, or an older one that has no such answer, is `Done(null)`: no
     * answer to give, as before.
     */
    private fun pollAnswer(callPackage: String): VoipAnswerPoll.Result =
        VoipAnswerPoll.bounded(log = { AppLogger.w(TAG, it.render()) }) { RecorderConnection.service?.voipCallAnswered(callPackage) }

    /** The answer-hold loop of this call; see [VoipAnswerHoldLoop] for why every step asks [isHoldLive] (N17). */
    private fun holdUntilAnswered(context: Context, callPackage: String): Job = ioLaunch {
        val owner = coroutineContext[Job]
        val normalMode = startedViaNormalMode
        val host = object : VoipAnswerHoldLoop.Host {
            override fun isLive(): Boolean = isHoldLive(owner)
            override fun poll(): VoipAnswerPoll.Result = pollAnswer(callPackage)
            override fun ringAnswered(): Boolean = answeredByRing.get() ||
                VoipRingMemory.verdict(callPackage, android.os.SystemClock.elapsedRealtime()) == VoipRingMemory.Verdict.ANSWERED_RING
            override suspend fun awaitRingAnswer(ms: Long): Boolean = ringAnswerSignal.await(ms, { ringAnswered() })
            override fun setHeld(hold: Boolean): Boolean = holdEncode(context, hold, owner)
            override fun recordingFromNow(): Boolean = announceRecordingFromNow(context, owner)
            override fun record(line: SafeLine) = CallEndLog.record(context, line)
            override fun debug(line: String) = AppLogger.i(TAG, line)
        }
        VoipAnswerHoldLoop(host, normalMode).run()
    }

    /** The learning poll of an unheld normal-mode call; see [VoipAnswerHoldLoop.learn]. It owns [answerHoldJob] so it ends with the call. */
    private fun learnAnswerSignal(context: Context, callPackage: String): Job = ioLaunch {
        val owner = coroutineContext[Job]
        val host = object : VoipAnswerHoldLoop.Host {
            override fun isLive(): Boolean = isHoldLive(owner)
            override fun poll(): VoipAnswerPoll.Result = pollAnswer(callPackage)
            override fun ringAnswered(): Boolean = false
            override suspend fun awaitRingAnswer(ms: Long): Boolean { delay(ms); return false }
            override fun setHeld(hold: Boolean): Boolean = false
            override fun recordingFromNow(): Boolean = false
            override fun record(line: SafeLine) = CallEndLog.record(context, line)
            override fun debug(line: String) = AppLogger.i(TAG, line)
            override fun learnedAnswerSignal() {
                // Off the main thread (ioLaunch); the commit and the line both happen outside any lock of ours.
                val learned = VoipAnswerSignal.learn(context, callPackage)
                CallEndLog.record(context, SafeLine.of(if (learned) VoipLines.HOLD_SIGNAL_LEARNED else VoipLines.HOLD_SIGNAL_NOT_SAVED, Arg.pkg(callPackage)))
            }
        }
        VoipAnswerHoldLoop(host, startedViaNormalMode).learn()
    }

    /**
     * Whether [owner] is still the answer hold of the call being recorded. Under the lock, so the loop's first look
     * waits for [onCallStarted] to have stored its job, and a look after [onCallEnded] sees the call is over.
     */
    @Synchronized
    private fun isHoldLive(owner: Job?): Boolean = recording && owner != null && answerHoldJob === owner

    /** "Recording started" once the hold lets the call be recorded (N17). Not over the user's own pause. */
    @Synchronized
    private fun announceRecordingFromNow(context: Context, owner: Job?): Boolean {
        if (!isHoldLive(owner)) return false
        if (!paused) RecordingNotificationHelper(context).showRecordingStarted()
        return true
    }

    /**
     * Holds or releases the encode for the answer wait, through the same binder pause the user's
     * Pause button uses. The user's own pause outranks a release: a recording they paused while it
     * was held stays paused when the call is answered. Returns false, changing nothing, when [owner]'s call is over.
     */
    @Synchronized
    private fun holdEncode(context: Context, hold: Boolean, owner: Job?): Boolean {
        if (!isHoldLive(owner)) return false
        heldForAnswer = hold
        if (!hold && paused) return true
        runCatching { RecorderConnection.service?.setVoipPaused(hold) }
            .onFailure { AppLogger.w(TAG, "setVoipPaused for the answer hold failed: ${it.message}") }
        if (hold) clock.pause() else clock.resume()
        VoipRecordingNotification.show(context, currentAppLabel, PendingFlags.count(), paused || hold)
        return true
    }

    /**
     * The identity job of the running recording (G03-A, BabApps #450 / #433 §2.3, H2): reads at 3, 8 and 20 s into the call,
     * off the main thread and outside the lock, each bounded ([VoipIdentityReader]). [VoipIdentityJob] decides: relabel on
     * CONFIRMED reads; a late discard only by its strict rule, never for a [manual] start. Every act checks, under the lock,
     * that the recording it read for is still the running one, so nothing reaches the next call. Cancelled at the call's end.
     */
    private fun runIdentityJob(context: Context, start: CallAppIdentity.Verdict, manual: Boolean, viaNormalMode: Boolean): Job {
        val call = pending
        val episode = currentEpisode
        val job = VoipIdentityJob(start, manual)
        identityJob = job
        val gate = DeepReadGate { android.os.SystemClock.elapsedRealtime() }
        val calibration = VoipTelGateCalibration.forCall()   // BabApps #579 D25: after this job's own read (L2)
        return ioLaunch {
            var elapsed = 0L
            var lastKey = identityKey(start)
            for (at in VoipLateCaller.RETRY_DELAYS_MS) {
                delay(at - elapsed)
                elapsed = at
                // At most 1 + MAX_CONFIRM_READS reads per slot: the loop is bounded by its count, never open-ended (G-2).
                for (round in 0..MAX_CONFIRM_READS) {
                    if (!recording || pending !== call) return@ioLaunch
                    val read = VoipIdentityReader.read(context, RecorderConnection.service, slot = VoipIdentityReader.JOB_SLOT, gate = gate)
                    if (read.identity.kind == CallAppIdentity.Kind.UNKNOWN) job.onReadMissed()
                    val key = identityKey(read)
                    if (key != lastKey) {
                        lastKey = key
                        CallEndLog.record(context, SafeLine.of(VoipLines.CO_IDENTITY_JOB, Arg.seq(episode), Arg.seconds(elapsed / 1000), summaryOf(read)))
                    }
                    val action = if (read.identity.kind == CallAppIdentity.Kind.UNKNOWN) VoipIdentityJob.Action.None else job.onRead(read)
                    when (action) {
                        VoipIdentityJob.Action.None -> Unit
                        VoipIdentityJob.Action.ConfirmRead -> {
                            if (round == MAX_CONFIRM_READS) { job.onReadMissed(); break }
                            delay(VoipLateCaller.CONFIRM_DELAY_MS)
                            elapsed += VoipLateCaller.CONFIRM_DELAY_MS
                            continue
                        }
                        is VoipIdentityJob.Action.Relabel -> onIdentityRelabel(context, call, action.pkg, manual)
                        is VoipIdentityJob.Action.Discard -> { onSwitchedOffAppFoundLate(context, call, action.pkg, elapsed); return@ioLaunch }
                    }
                    if (!viaNormalMode && recording && pending === call) calibration.afterIdentityRead(context, RecorderConnection.service, read)
                    break
                }
            }
        }
    }

    /** An app whose call was recorded with a CONFIRMED identity is "seen": grouped as a calling app and kept out of Turn all off. Off the main thread. */
    private fun noteSeen(context: Context, pkg: String?) {
        if (pkg == null) return
        ioLaunch {
            if (!VoipCallApps.noteSeen(context, pkg)) AppLogger.w(TAG, "the seen-app note could not be saved (tried again at the next call)")
        }
    }

    private fun identityKey(v: CallAppIdentity.Verdict): String = "${v.identity.kind}|${v.identity.label?.pkg}|${v.skipCandidate}"

    /**
     * The identity job's discard (APP_SWITCHED_OFF_LATE): two consecutive CONFIRMED reads of the excluded [pkg], no other app
     * ever seen in the call, not a manual start. Nothing has been published — app recordings publish only at the end — so
     * ending and discarding the staged file here leaves no trace.
     */
    @Synchronized
    private fun onSwitchedOffAppFoundLate(context: Context, call: SafHelper.SafResult?, pkg: String, atMs: Long) {
        if (!recording || pending !== call) {
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_LATE_DISCARD_AFTER_END))
            return
        }
        CallEndLog.record(context, SafeLine.of(VoipLines.CO_CONFIRMED_TWICE_SWITCHED_OFF, Arg.seq(currentEpisode), Arg.pkg(pkg), Arg.seconds(atMs / 1000)))
        discardLate = VoipOutcome.Reason.APP_SWITCHED_OFF_LATE
        discardLateApp = pkg
        onCallEnded(context)
    }

    /** The identity job named the call's app (a CONFIRMED read, M5): label, notification, direction and the caller lookup. */
    @Synchronized
    private fun onIdentityRelabel(context: Context, call: SafHelper.SafResult?, pkg: String, manual: Boolean) {
        if (!recording || pending !== call) return
        val label = VoipAppLabels.labelFor(context, pkg)?.let { sanitiseForFileName(it) }?.takeIf { it.isNotEmpty() }
        CallEndLog.record(context, SafeLine.of(VoipLines.CO_RELABEL, Arg.seq(currentEpisode), Arg.pkg(pkg)))
        lateAppLabel = label
        refreshStagingNoteName()
        currentAppLabel = label
        currentCallPackage = pkg
        noteSeen(context, VoipCallApps.seenCandidate(startedViaNormalMode, confirmed = true, pkg = pkg))   // a relabel follows CONFIRMED reads
        if (directionJob == null) directionJob = readDirection(pkg)
        VoipRecordingNotification.show(context, label, PendingFlags.count(), paused || heldForAnswer)
        if (lateCaller == null) {
            lateCallerJob?.cancel()
            lateCallerJob = askAgainForCaller(context, pkg, manual, firstIsStart = false)
        }
    }

    /**
     * Reads the caller from [callPackage]'s call notification: at once (the capture is already open, #255), then at
     * [VoipLateCaller.RETRY_DELAYS_MS]. Each read is bounded. Found, it names the file at publish and gets the ignore check
     * (#51) off the main thread: an ignored caller (not [manual]) stops the capture and discards it before publishing,
     * IGNORED_AT_START when it was the start's first read ([firstIsStart], L1), IGNORED_LATE after.
     */
    private fun askAgainForCaller(context: Context, callPackage: String, manual: Boolean, firstIsStart: Boolean): Job {
        val call = pending
        return ioLaunch {
            var elapsed = 0L
            for ((i, at) in (listOf(0L) + VoipLateCaller.RETRY_DELAYS_MS).withIndex()) {
                delay(at - elapsed)
                elapsed = at
                if (!recording || pending !== call) return@ioLaunch
                val service = RecorderConnection.service ?: return@ioLaunch
                val found = readCallerName(service, callPackage) ?: continue
                lateCaller = found
                refreshStagingNoteName()
                AppLogger.i(TAG, "Caller name found ${at / 1000} s into the call")
                if (manual) return@ioLaunch
                val check = VoipIgnoredCallers.checkOffMain(context, found)
                for (checked in check.safeLines) {
                    val line: SafeLine = checked
                    CallEndLog.record(context, line)
                }
                if (check.ignored) {
                    onCallerIgnored(context, call, if (i == 0 && firstIsStart) VoipOutcome.Reason.IGNORED_AT_START else VoipOutcome.Reason.IGNORED_LATE, callPackage)
                }
                return@ioLaunch
            }
            AppLogger.i(TAG, "No caller name on the call notification after ${elapsed / 1000} s; the recording stays nameless")
        }
    }

    /** One bounded caller-name read; a timeout, throw or busy slot is "no name this time". */
    private fun readCallerName(service: IRecorderService, pkg: String): String? =
        when (val r = com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.VOIP_CALLER, CALLER_READ_CAP_MS) { service.voipCallerName(pkg) }) {
            is com.baba.callvault.integrations.adb.BoundedResult.Done -> r.value
            else -> null
        }

    /** The caller is on the ignore list: stop and discard before publishing, only if [call] is still the running recording. */
    @Synchronized
    private fun onCallerIgnored(context: Context, call: SafHelper.SafResult?, reason: VoipOutcome.Reason, pkg: String) {
        if (!recording || pending !== call) {
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_IGNORE_CHECK_AFTER_END))
            return
        }
        AppLogger.i(TAG, "The caller is on the ignore list; stopping and discarding this recording")
        discardLate = reason
        discardLateApp = pkg
        onCallEnded(context)
    }

    /**
     * Starts the capture for a call the worker decided to record, from its thread. A recorder that is not connected is
     * remembered for this episode ([VoipStartRecovery]); its next connection starts this call once, through today's path.
     */
    internal fun startFromWorker(context: Context, request: StartRequest): StartResult {
        val missing = RecorderConnection.service == null
        val result = runCatching { onCallStartedThenLog(context, request.manual, request.viaNormalMode, callDetectedAt = request.callDetectedAt, start = request) }
            .onFailure { AppLogger.w(TAG, "VoIP start failed: ${it.message}") }
            .getOrDefault(StartResult.NOT_STARTED)
        if (missing && !recording && request.isLive()) {
            VoipStartRecovery.register(request.episode, request.manual, recorderUp = { RecorderConnection.service != null })
        }
        return result
    }

    /** Starts that post no notice of their own: a re-entry (§2.5, one message per call) and the one extra start (§5.1). */
    private val NO_NOTICE_TRIGGERS = setOf(VoipStartEffects.TRIGGER_RECONNECT, VoipStartEffects.TRIGGER_NEW_PLAYER)

    /** One of the recorder's small facts by key (the start attempt, its refusal reason), bounded; null when it did not answer. */
    private fun readRecorderFact(service: IRecorderService, key: String): String? =
        when (val r = com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.VOIP_START_FACT, START_ID_READ_CAP_MS) { service.diagnosticDump(key, null) ?: "" }) {
            is com.baba.callvault.integrations.adb.BoundedResult.Done -> r.value
            else -> null
        }

    /** What a start did, for the worker (G03-A r2): TOO_LATE arms the one extra start on a new player (§5.1). */
    internal enum class StartResult { STARTED, DEFERRED, TOO_LATE, REFUSED, NOT_CONNECTED, NOT_STARTED }

    /**
     * [reportMissed], but only when the phone actually looks like it is on a call — issue #29.
     *
     * **Why a gate is needed at all.** The detector's only signal is `MODE_IN_COMMUNICATION`, which is
     * a routing state: an app that plays a voicemail through the earpiece takes it too. Every such
     * playback reached the code below and told the user a call had gone unrecorded, and wrote an
     * unexplained gap into the health record. The reporter of issue #29 hit that on every voicemail he
     * played, and each replay did it again.
     *
     * **The gate never costs a recording.** It sits in front of the *report*, not in front of the
     * recording, precisely because [CallEvidence] can be wrong: an app that captures with plain `MIC`,
     * or that opens its capture a moment after the mode flips, will not corroborate. The price of that
     * is a warning we do not print — never a call we do not record.
     */
    private fun reportMissedIfReal(context: Context, messageRes: Int, prerequisite: Prerequisite?) {
        // #469: the app-call path decides this call's notice itself (posted, or kept quiet by its own policy); the hand-off adds none.
        VoipArmState.onReceiverTold(android.os.SystemClock.elapsedRealtime())
        // #561: the calling app opens its capture seconds after the mode flips: the #29 evidence is read again while this call lasts.
        val endsAtMiss = callEnds
        MissEvidenceRecheck.forMiss(context, sameCall = { callEnds == endsAtMiss }) { app -> reportMissed(app, messageRes, prerequisite) }
    }

    /**
     * Says out loud that a VoIP call went unrecorded.
     *
     * **Why there is no retry here.** The obvious fix — wait a moment for the daemon and start late —
     * cannot work. Capture depends on a dynamic audio policy the daemon registers, and Android fixes
     * a track's routing when the track is *created*: `startVoipRecording` refuses outright with
     * "policy was not armed before the call" for exactly this reason. By the time we notice the call,
     * its audio is already routed. Arming is re-done on every fresh daemon binder
     * (`RecorderConnection.onDaemonReady`), which is what keeps the window small; a call that lands
     * inside it is lost, and no amount of waiting recovers it.
     *
     * So the only honest thing left is to tell the user, because the alternative is what shipped
     * until now: a call recorded by nobody and mentioned by nobody. That is the worst outcome a call
     * recorder has — worse than a duplicate warning, worse than a bad recording — because the user
     * finds out weeks later, if ever.
     *
     * Both a notification (seen now, while they remember the call) and a status-card entry (still
     * there tomorrow). Reporting only, and wrapped: nothing here may throw into the call path.
     *
     * @param prerequisite the user-owned setting to blame, where there is one. Null for a transient
     *   fault of ours, which is recorded as an unexplained gap instead — the two must never blur,
     *   since one excuses the miss and the other is precisely the failure worth chasing.
     */
    private fun reportMissed(context: Context, messageRes: Int, prerequisite: Prerequisite?, outage: OutageNoticeLedger.Kind? = null) {
        VoipArmState.onReceiverTold(android.os.SystemClock.elapsedRealtime())   // #469: as in reportMissedIfReal
        // The user turned recording off on purpose (a tester's master switch): a call they chose not to
        // record is not a miss to warn about — neither the notification nor the status-card gap. Matches
        // the carrier sweep's master-switch gate in HomeViewModel.sweepSetupHealth.
        if (!AppPreferences(context).getRecordingState().isRecordingAllowed) {
            AppLogger.i(TAG, "Master recording switch is off — not warning about this deliberately-skipped app call")
            return
        }
        // Reading health can fail; a failure there must not decide to shout. False is the quiet
        // direction, and matches the carrier path's gate in `recordMissedForMissingPrerequisite`.
        val everWorked = runCatching { SetupHealthStore(context).read().everRecorded }
            .getOrDefault(false)

        when (VoipMissPolicy.report(everWorked, prerequisite)) {
            MissReport.SILENT -> {
                AppLogger.i(TAG, "An app call went unrecorded, but no call has ever recorded here — staying quiet")
                return
            }

            MissReport.EXCUSED, MissReport.UNEXPLAINED -> Unit
        }

        // BabApps #554 C3: a not-ready miss goes to the outage notice (alert first, quiet update after); the others keep their own.
        val plain = { runCatching { RecordingNotificationHelper(context).showErrorNotice(messageRes, NoticeRoute.APP) }.onFailure { AppLogger.w(TAG, "Could not warn about the missed VoIP call: ${it.message}") }; Unit }
        if (outage == null) plain() else OutageMissNotice.notifyOrFallback(outage, { OutageMissNotice.notify(context, outage) }, plain) { CallEndLog.record(context, it) } // R2-M2

        // Separately guarded from the notification: one is seen now, the other is still there
        // tomorrow, and a failure to write the second must not cost the first.
        runCatching {
            val now = System.currentTimeMillis()
            val store = SetupHealthStore(context)
            // Labelled "App call": there is no number and no contact to name it by, and the card
            // saying which kind of call went missing is most of what makes it actionable.
            val label = context.getString(R.string.voip_missed_label)
            if (prerequisite != null) store.recordMissedWhileNotReady(now, label, prerequisite)
            else store.recordGap(now, label)
        }.onFailure { AppLogger.w(TAG, "Could not record the missed VoIP call: ${it.message}") }
    }

    /**
     * Records a mark at the current position in the app call being recorded.
     *
     * No pause exists on this path, so the clock never stops; the offset is simply time since the
     * recording began. Silently ignored when nothing is recording, which is what a stale
     * notification action looks like.
     */
    fun markMoment(context: Context) {
        val at = clock.audioElapsedMs()
        if (!recording || at == null) {
            AppLogger.w(TAG, "Mark pressed with no VoIP recording running; ignoring.")
            return
        }
        PendingFlags.add(at)
        // Re-post so the button's own label shows the new count — the only confirmation that is
        // actually visible with the shade open.
        VoipRecordingNotification.show(context, currentAppLabel, PendingFlags.count(), paused)
        RecordingNotificationHelper(context).showFlagToast(PendingFlags.count())
        AppLogger.i(TAG, "Marked ${at}ms into the VoIP recording (${PendingFlags.count()} so far).")
    }

    /**
     * Pauses or resumes the recording of the app call in progress.
     *
     * The daemon owns the encode on this path, so the pause has to travel over the binder. A daemon
     * left over from an older APK does not implement `setVoipPaused`, and the call throws; when that
     * happens nothing changes and the notification keeps saying what is actually true, rather than
     * showing "Paused" over a recording that is still running.
     */
    fun setPaused(context: Context, pause: Boolean) {
        if (!recording) {
            AppLogger.w(TAG, "Pause pressed with no VoIP recording running; ignoring.")
            return
        }
        val ok = runCatching { RecorderConnection.service?.setVoipPaused(pause); true }
            .onFailure { AppLogger.w(TAG, "setVoipPaused failed (old daemon?): ${it.message}") }
            .getOrDefault(false)
        if (!ok) return

        paused = pause
        // Resume pressed while the encode is held for the answer: the user has decided to record
        // now, so the hold is over rather than re-applied on the next poll.
        if (!pause && heldForAnswer) releaseHoldForUser(context)
        // The clock follows the encode, or every mark placed after a pause lands late in the file by
        // the length of that pause — the same rule the carrier path follows.
        if (pause) clock.pause() else clock.resume()
        VoipRecordingNotification.show(context, currentAppLabel, PendingFlags.count(), paused)
    }

    /**
     * Ends the answer hold because the user pressed Resume. The hold loop is cancelled, so it will never say
     * "Recording started"; that is said here instead, through the same path, which says nothing once the call is
     * over (review N17 second pass). Under the lock, so it cannot interleave with the loop's own release.
     */
    @Synchronized
    private fun releaseHoldForUser(context: Context) {
        if (!heldForAnswer) return
        val owner = answerHoldJob
        heldForAnswer = false
        if (!announceRecordingFromNow(context, owner)) {
            AppLogger.i(TAG, "Resume released the answer hold, but its call is already over; nothing announced")
        }
        owner?.cancel()
        answerHoldJob = null
        AppLogger.i(TAG, "App-call recording released by the user before the answer")
    }

    /**
     * Holds the recording open while a carrier call takes over, and resumes it into the SAME file.
     *
     * This is not [setPaused]. A pause keeps the microphone; this gives it up, because it has to — a
     * second voice AudioRecord open during a carrier recording silently drops the user's own side of
     * the phone call, which would trade a split app recording for a half-broken phone one.
     *
     * Returns false when the daemon could not do it, which is the signal for the caller to fall back
     * to the old behaviour and simply end the recording. A daemon left over from an older APK does
     * not have this method, and pretending it worked would hold a file open that nothing is writing.
     */
    fun setSuspendedForCarrierCall(context: Context, suspend: Boolean): Boolean {
        if (!recording) return false
        val ok = runCatching { RecorderConnection.service?.setVoipSuspended(suspend); true }
            .onFailure { AppLogger.w(TAG, "setVoipSuspended failed (old daemon?): ${it.message}") }
            .getOrDefault(false)
        if (!ok) return false

        isSuspendedForCarrierCall = suspend
        // The clock follows, so a mark placed after the phone call still lands in the right place in
        // a file that does not contain the held stretch.
        if (suspend) clock.pause() else clock.resume()
        VoipRecordingNotification.show(
            context, currentAppLabel, PendingFlags.count(), paused, heldForCall = suspend
        )
        AppLogger.i(
            TAG,
            if (suspend) "App-call recording held open for a carrier call"
            else "App-call recording resumed into the same file"
        )
        return true
    }

    /**
     * What the audio stack logged during a call whose far party stayed silent, and the vendor's audio switches
     * (the vivo investigation, 2.4.4-rc4).
     *
     * **Off the main thread, always.** `voip_audio_log` greps the device log in the recorder host and takes
     * many seconds; run inline from [onCallEnded] — which the call detector calls on the main thread, holding
     * this object's lock — it froze the app until Android declared it not responding (OP9, 2026-09-29, after
     * an unanswered WhatsApp call). Diagnostics may be late; the app may never wait for them.
     */
    private fun logOneSidedDiagnostics() {
        Thread {
            runCatching {
                RecorderConnection.service?.diagnosticDump("vivo_audio_props", null)
                    ?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.joinToString(" | ")
                    ?.let { AppLogger.i(TAG, "App-call vivo_audio_props: $it") }
            }
            runCatching {
                RecorderConnection.service?.diagnosticDump("voip_audio_log", null)
                    ?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toList().orEmpty()
                    .chunked(ROUTING_LINES_PER_LOG_LINE)
                    .forEachIndexed { i, part -> AppLogger.i(TAG, "App-call voip_audio_log [${i + 1}]: ${part.joinToString(" | ")}") }
            }.onFailure { AppLogger.d(TAG, "voip_audio_log failed: ${it.message}") }
        }.apply { isDaemon = true; name = "cv-voip-diagnostics" }.start()
    }

    /** Stops the in-flight VoIP recording, if any. Idempotent. */
    /**
     * @param neverConnected the call ended after a ring-time wait with no call-voice player ever seen
     *   and call mode never back (BabApps item 107): a ring, not a conversation. Discarded quietly.
     */
    @Synchronized
    fun onCallEnded(context: Context, neverConnected: Boolean = false, endSeenAtMs: Long? = null, endedForPhoneCall: Boolean = false) {
        try {
            stopAtCallEnd(context, neverConnected, endSeenAtMs, endedForPhoneCall)
        } finally {
            // C3: last, after the stop and publish (which can take seconds): an update install held back by this call
            // is announced as ready (one notice, no install). Never throws.
            UpdateReadyNotice.onAnyCallEnded(context); RecorderLeftovers.onAnyCallEnded(context) // #701: a read of the recorder this call turned away
        }
    }

    private fun stopAtCallEnd(context: Context, neverConnected: Boolean, endSeenAtMs: Long?, endedForPhoneCall: Boolean) {
        if (!recording) {
            takeNotReadyAtEnd(context)
            callEnds++
            return
        }
        callEnds++
        val key = appCallKey
        appCallKey = null
        val liveStaging = pending?.stagingFile
        // C32: the FIRST sign of the ending (the detector stamps it when the audio mode leaves call mode, before the
        // debounce), else now; a recorder death after it (less the grace window) never counts.
        val callEndedAtMs = endSeenAtMs ?: android.os.SystemClock.elapsedRealtime()
        val startWatch = startBinderWatch
        startBinderWatch = null
        var deferred = false
        try {
            deferred = endRecording(context, neverConnected, startWatch, callEndedAtMs, key, endedForPhoneCall)
        } finally {
            startWatch?.close()
            // Only once the file is published, discarded, or knowingly left to the rescue (C12). A file whose finish is still
            // being waited for (BabApps #432 round 2, B1-1) stays live until that wait has decided; the wait releases it.
            if (!deferred) LiveStagingFiles.release(liveStaging)
            // A session that ends with no finishCallEnd (the stop threw) must not leave its alert-budget key behind.
            if (!deferred) endAppCallKey(key)
        }
    }

    /**
     * The end of a call whose start found the recorder not connected (review N18). The record is taken under the lock;
     * the check runs on its own thread (it asks the recorder, lists the staging folder and reads the library), so
     * neither the detector's main thread nor a phone call's start waits for it. The detector's after-call orphan check
     * may stop a kept orphan meanwhile: its staged file, or the library entry the rescue makes of it, still counts.
     * Not under the coordinator's lock: a stop in progress holds it for seconds, and a phone call's start must not
     * wait for that. [VoipNotReadyMiss] has its own.
     */
    private fun takeNotReadyAtEnd(context: Context) {
        val app = context.applicationContext
        val env = NotReadyEnv(app)
        val ended = notReadyMiss.takeAtEnd(callEnds, env) ?: return
        Thread {
            runCatching { notReadyMiss.settle(ended, env) }
                .onFailure { AppLogger.e(TAG, "The not-ready check at an app call's end failed: ${it.message}", it) }
        }.apply { isDaemon = true; name = "cv-voip-not-ready-check" }.start()
    }

    /** [VoipNotReadyMiss.Env] on the phone. */
    private class NotReadyEnv(private val context: Context) : VoipNotReadyMiss.Env {
        override fun now(): Long = System.currentTimeMillis()
        override fun captureSources(): List<Int>? = CallEvidence.activeCaptureSources(context)
        override fun inCommunication(): Boolean? = runCatching { context.getSystemService(android.media.AudioManager::class.java)?.mode }
            .getOrNull()?.let { it == android.media.AudioManager.MODE_IN_COMMUNICATION }
        override fun liveCallBeganAt(): Long? = OrphanRecorderSession.liveCallBeganAt(context)
        override fun recorderRecordingUnowned(): Boolean? {
            val service = RecorderConnection.service ?: return null
            return runCatching { service.isRecording() }
                .onFailure { AppLogger.w(TAG, "isRecording failed at the not-ready check: ${it.message}") }
                .getOrNull()?.let { it && !DaemonSessionOwnership.isOwnedHere }
        }
        override fun stagedFiles(): List<File> = runCatching {
            com.baba.callvault.system.storage.SafHelper.stagingDirOrNull(context)?.listFiles().orEmpty().toList()
        }.onFailure { AppLogger.w(TAG, "Could not list the staging folder at the not-ready check: ${it.message}") }
            .getOrDefault(emptyList())
        override fun isLiveStaging(file: File): Boolean = LiveStagingFiles.isLive(file)
        override fun catalogued(): List<Pair<String, Long?>>? = kotlinx.coroutines.runBlocking {
            RecordingCatalog.allOrNull(context)
        }?.map { entry ->
            // The rescue publishes under the name the recording was started with, which carries its start time.
            entry.displayName to (RecordingsRepository.parseName(entry.displayName).startedAtMillis
                ?: entry.lastModified.takeIf { it > 0L })
        }
        override fun record(line: SafeLine) = CallEndLog.record(context, line)
        override fun reportMiss() = reportMissed(context, R.string.voip_missed_not_ready, null, OutageNoticeLedger.Kind.SEEN)
        override fun reportPossible() = reportMissed(context, R.string.outage_calls_may_have_been_missed, null, OutageNoticeLedger.Kind.POSSIBLE)
    }

    /**
     * The body of [onCallEnded], under its lock: stop, then publish or discard. Returns true when the file's finish is still
     * being waited for in the background ([finishCallEnd] runs there and releases the staging file).
     */
    private fun endRecording(
        context: Context,
        neverConnected: Boolean,
        startWatch: VoipDaemonContinuity.StartBinderWatch?,
        callEndedAtMs: Long,
        key: Long?,
        endedForPhoneCall: Boolean,
    ): Boolean {
        recording = false; A11yCallWatch.stop()
        // The app call's recording ended: a transcription held for this call may go now (G10-C r2, M1). Only an enqueue.
        com.baba.callvault.transcription.TranscriptionKick.request(context, com.baba.callvault.transcription.TranscriptionKick.Reason.CALL_END)
        // A next recording of the same app moments from now is this call split, not a new outgoing one (C20).
        val callPkg = currentCallPackage
        currentCallPackage?.let { VoipRingMemory.noteRecordingEnded(it, android.os.SystemClock.elapsedRealtime()) }
        currentCallPackage = null
        val saf = pending
        pending = null
        lateCallerJob?.cancel()
        lateCallerJob = null
        lateAppJob?.cancel()
        lateAppJob = null
        answerHoldJob?.cancel()
        answerHoldJob = null
        routeJob?.cancel()
        routeJob = null
        // Ending while still held means nobody picked up: whatever the file holds is the moment
        // before the hold engaged, not a conversation. Discarded rather than published, so an
        // unanswered app call leaves nothing behind — the same as an unanswered phone call.
        // Never a normal-mode call (C31 rework): kept, whatever held it.
        val heldAtEnd = heldForAnswer
        val unanswered = VoipAnswerHold.discardAsUnanswered(heldAtEnd, startedViaNormalMode)
        if (heldAtEnd && !unanswered) {
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_HOLD_ENDED_KEEPING))
        }
        heldForAnswer = false
        val caller = lateCaller
        lateCaller = null
        // A call the recorder answered nothing about (an old recorder, every read failed) gets the generic label, never a guess.
        val lateApp = lateAppLabel ?: identityJob?.fallbackLabel
        lateAppLabel = null
        identityJob = null
        // The name the recording is published and catalogued under: what was learned late filled in.
        directionJob?.cancel()
        directionJob = null
        val callDirection = direction.getAndSet(null)
        val finalName: (String) -> String = { n -> VoipLateCaller.finalName(n, lateApp, caller, VoipDirection.nameToken(callDirection)) }
        // Straight away, not after the file work below: the controls describe a recording that has
        // already stopped, and a Stop button that lingers invites a second press at a moment when
        // the next call may already be starting.
        VoipRecordingNotification.dismiss(context)
        val wallRecordedMs = clock.audioElapsedMs()
        clock.reset()
        currentAppLabel = null
        paused = false
        isSuspendedForCarrierCall = false
        val recorder = RecorderConnection.service
        runCatching { recorder?.stopRecording() }
            .onFailure { AppLogger.w(TAG, "stopRecording failed: ${it.message}") }
        // Gate review item 3: the session is only "ended" once the recorder says it is not recording. A dead or
        // unreachable recorder is not recording anything.
        val recorderReadsRecording = recorder?.let { r -> runCatching { r.isRecording() }.getOrNull() } ?: false
        DaemonSessionOwnership.release(this)
        // The recorder's one answer about this call, read once and before any early return: the slot holding it is
        // overwritten at the next start. Review N21b: how the recorder had to build or start this call's sink and mic
        // when the normal way failed (vivo's constructor crash, the rebuild, a shell Application) goes to the
        // always-on log for every app call, recorded, failed or discarded. Nothing when every record was built
        // normally, or from an older recorder.
        val diagnosticsRead = runCatching { recorder?.let { com.baba.callvault.server.RecorderDiagnostics.read(it, context.applicationInfo?.sourceDir) } }
            .onFailure { AppLogger.w(TAG, "Could not read the app-call capture health: ${it.message}") }
            .getOrNull()
        val diagnostics = diagnosticsRead?.plain
        // The typed start failure of a trusted recorder (its SafeWire field), kept for the "capture did not start" line below.
        val startFailureLine: SafeLine? = diagnosticsRead?.lines?.firstOrNull { it.template == RecorderLines.VOIP_START_FAILED }
        CaptureRecoveryLog.split(diagnostics).second?.let { CallEndLog.record(context, SafeLine.of(VoipLines.CO_CAPTURE_RECOVERY, RecorderRecoveryText.summary(it))) }
        // #278 (G12-A1 round 2 L1): the app call's route, from the recorder's own answer (an app-call capture writes no path line
        // today, so this reads "not reported"; no answer reads "unknown").
        CallEndLog.record(context, SafeLine.of(VoipLines.CO_ROUTE, RouteRead.arg(diagnostics)))
        // The per-side level record rides on the same text; it is read here and cut from the health that is logged (it is long).
        val appLevels = CaptureLevels.parse(diagnostics)
        val captureHealth = CaptureRecoveryLog.split(diagnostics?.let { CaptureLevels.strip(it) }).first
        // #693: this capture's own finish line confirms its stop first; the shared flag may read a carrier capture started since.
        val stopVerdict = RecorderFinish.stopVerdict(recorderReadsRecording, diagnostics, voipStartFinishId)
        if (stopVerdict != RecorderFinish.StopVerdict.STOPPED) CallEndLog.record(context, SafeLine.of(VoipLines.CO_STOP_VERDICT, Arg.code(stopVerdict)))
        if (stopVerdict.stillRecording) {
            SpeakerTrackLog.voip(context, saf?.fileName, appLevels, "", late = true)
            // Not stopped. Its file stays a KNOWN session (the key is kept): a phone call starting now finds an orphan
            // older than its own beginning, stops it and records, instead of adopting it. Nothing is published from a
            // file still being written; the cut-off rescue saves it under its own name once it is stopped.
            CallEndLog.record(context, VoipOutcome.safeLine(VoipOutcome.Reason.NOT_STOPPED, wallRecordedMs, saf?.stagingFile?.length()))
            AppLogger.w(TAG, "App-call recording did not confirm it stopped; not publishing a file still being written")
            runCatching { saf?.descriptor?.close() }
        runCatching { saf?.journalFd?.close() } // idempotent: the start already closed it when it ran
            CutOffRescueWorker.schedule(context)
            return false
        }
        // Everything below reads this call only, snapshotted now: a next app call may start while the finish is waited for.
        val hostIsStart = VoipDaemonContinuity.hostIsStartHost(startWatch, RecorderConnection.service?.asBinder())
        var speakerReadFailed = false
        val c = EndCapture(
            saf = saf, neverConnected = neverConnected, wallRecordedMs = wallRecordedMs, callPkg = callPkg,
            finalName = finalName, callDirection = callDirection, unanswered = unanswered,
            discardLate = discardLate.also { discardLate = null },
            discardApp = (discardLateApp ?: callPkg).also { discardLateApp = null },
            wasNormalMode = startedViaNormalMode.also { startedViaNormalMode = false },
            lateStart = startedLate.also { startedLate = false },
            answerWaitedOnNormalMode = normalModeAnswerWanted.also { normalModeAnswerWanted = false },
            answerSeen = answeredByRing.get(), codecMime = codecMime,
            diedAtMs = startWatch?.diedAtMs(), startedAtMs = startWatch?.startedAtMs, callEndedAtMs = callEndedAtMs,
            startHostIsCurrent = hostIsStart, startFailureLine = startFailureLine,
            // The call's marks, taken here at the stop (N2-007): the next call's start can no longer take or clear them.
            marks = PendingFlags.drain(),
            // This call's speaker turns, asked of the recorder the call started on and only of it (N2-050): the next call's recorder session
            // would answer with that call's turns.
            speakerTurns = if (hostIsStart && stopVerdict.speakerTurnsAreOwn) runCatching { RecorderConnection.service?.speakerTurns().orEmpty() }.onFailure { speakerReadFailed = true }.getOrDefault("") else "",
            farHeardRead = if (hostIsStart) runCatching { RecorderConnection.service?.voipFarPartyHeard() }.getOrNull() else null,
        )
        // BabApps #432 round 2 (B1-1): the capture thread finishes the file after the stop returns. Nothing is published, moved,
        // deleted or ended until the recorder's finish line for this capture is final, or the 7 s bound has passed.
        val finish = RecorderFinish.atRelease(diagnostics, expectedId = voipStartFinishId, memo = RecorderFinish.sharedMemo, binder = recorder?.asBinder())
        voipStartFinishId = null
        SpeakerTrackLog.voip(context, saf?.fileName ?: saf?.displayName, appLevels, c.speakerTurns, finish.waitLate, speakerReadFailed)
        c.endedForPhoneCall = endedForPhoneCall
        val staging = saf?.stagingFile
        // BabApps #698: a file that is finished already is waited for only when the start of the call can be corrected.
        val opening = if (finish.waitLate) null else openingToFix(context, c, finish.state, finish.id, diagnostics)
        if ((finish.waitLate || opening != null) && finish.id != null && recorder != null && staging != null) {
            val id = finish.id
            // Round 6 (R5-1): the end-of-call Microphone read starts NOW, at the stop, and is stamped now, so the 3 s rule measures
            // against the real end; the finish gate below delays only the publish. Only for a call that is kept.
            if (c.discardLate == null && !c.neverConnected) {
                c.endedAtElapsed = android.os.SystemClock.elapsedRealtime()
                c.endMicRead = EndMicRead.start(::ioLaunch, { MicPrivacy.readNow(context, "app call end") }, android.os.SystemClock::elapsedRealtime)
            }
            if (finish.waitLate) CallEndLog.record(context, SafeLine.of(VoipLines.CO_RECORDER_STILL_FINISHING, Arg.seconds(VoipFinishGate.BOUND_MS / 1000)))
            ioLaunch {
                try {
                    // A final first read is never read again (#698, H1): once a newer capture is accepted, a later answer is not this call's.
                    if (opening != null) {
                        fixOpening(context, recorder, staging, opening)
                        finishCallEnd(context, c, diagnostics, finish.state, key)
                        return@ioLaunch
                    }
                    val line = VoipFinishGate.await(
                        read = {
                            // Each read bounded: TIMEOUT MEANING "no answer this poll"; the gate's bound then decides.
                            when (val a = com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.VOIP_FINISH_READ, FINISH_READ_CAP_MS) { com.baba.callvault.server.RecorderDiagnostics.read(recorder, context.applicationInfo?.sourceDir)?.plain ?: "" }) {
                                is com.baba.callvault.integrations.adb.BoundedResult.Done -> a.value
                                else -> null
                            }
                        },
                        id = id,
                    )
                    val confirmed = RecorderFinish.atRelease(line, expectedId = id).state == FinishState.FINALISED
                    if (!confirmed) CallEndLog.record(context, SafeLine.of(VoipLines.CO_FILE_NOT_CONFIRMED, Arg.seconds(VoipFinishGate.BOUND_MS / 1000)))
                    val state = if (confirmed) FinishState.FINALISED else FinishState.UNFINALISED
                    // The later answer may hold only this call's finish line; its levels and health are then in the first one (#698, D15).
                    val text = line?.takeIf { CaptureLevels.parse(it) != null } ?: diagnostics ?: line
                    val offer = listOf(line, diagnostics).firstOrNull { OpeningLine.linesIn(it).isNotEmpty() }
                    openingToFix(context, c, state, id, offer)?.let { fixOpening(context, recorder, staging, it) }
                    finishCallEnd(context, c, text, state, key)
                } catch (e: Throwable) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    AppLogger.e(TAG, "Finishing the app call after its file was done failed: ${e.message}", e)
                } finally {
                    LiveStagingFiles.release(staging)
                    endAppCallKey(key)
                }
            }
            return true
        }
        finishCallEnd(context, c, diagnostics, finish.state, key)
        return false
    }

    /**
     * What the recorder offers to correct the start of this call with (BabApps #698), or null: nothing offered, a call that is not
     * kept, a file that is not finished, or a call ended for a phone call. Logs the recorder's `opening:` line for every call.
     */
    private fun openingToFix(context: Context, c: EndCapture, state: FinishState, id: Long?, diagnostics: String?): OpeningLine.Ready? {
        OpeningLine.linesIn(diagnostics).mapNotNull(OpeningLine::typed).forEach { CallEndLog.record(context, it) }
        if (state != FinishState.FINALISED || c.discardLate != null || c.neverConnected || c.unanswered) return null
        val kept = when (val read = OpeningLine.read(diagnostics, id)) {
            OpeningLine.Read.Nothing -> return null
            OpeningLine.Read.Unusable -> OpeningFix.Reason.LINE
            is OpeningLine.Read.Offer -> if (!c.endedForPhoneCall) return read.ready else OpeningFix.Reason.PHONE_CALL
        }
        CallEndLog.record(context, SafeLine.of(EchoStartLines.FIX_KEPT, Arg.code(kept)))
        return null
    }

    /** Off the main thread, before the publish. Whatever happens in it, [staging] is then a complete recording to publish. */
    private fun fixOpening(context: Context, recorder: IRecorderService, staging: File, opening: OpeningLine.Ready) {
        runCatching { OpeningFix(OpeningFix.worldFor(context, recorder)) { CallEndLog.record(context, it) }.run(staging, opening) }
            .onFailure { AppLogger.e(TAG, "Correcting the start of the app call failed: ${it.message}", it) }
    }

    /** What [finishCallEnd] needs of the call that ended, taken before any wait (round 2, B1-1). */
    private class EndCapture(
        val saf: SafHelper.SafResult?,
        val neverConnected: Boolean,
        val wallRecordedMs: Long?,
        val callPkg: String?,
        val finalName: (String) -> String,
        val callDirection: RecordingDirection?,
        val unanswered: Boolean,
        val discardLate: VoipOutcome.Reason?,
        /** The package the late discard's outcome line names (G03-A). */
        val discardApp: String?,
        val wasNormalMode: Boolean,
        val answerWaitedOnNormalMode: Boolean,
        val answerSeen: Boolean,
        val codecMime: String,
        val diedAtMs: Long?,
        val startedAtMs: Long?,
        val callEndedAtMs: Long,
        val startHostIsCurrent: Boolean,
        /** The typed start failure the recorder sent with this call's capture health (a trusted recorder only); null otherwise. */
        val startFailureLine: SafeLine?,
        /** Started by a recorder that connected after the call began (BabApps #500). */
        val lateStart: Boolean,
        val farHeardRead: Boolean?,
        /** The call's marks, taken at the stop (N2-007). */
        val marks: List<Long>,
        /** The speaker turns the recorder measured for this call, read at the stop (N2-050). */
        val speakerTurns: String,
    ) {
        /** Set at the stop on a deferred finish (round 6); null means "stamp and start where the call is known kept". */
        @Volatile var endedAtElapsed: Long? = null
        @Volatile var endMicRead: EndMicRead? = null
        /** Ended because a phone call was answered (#698): nothing may then compete with that call's recording. */
        @Volatile var endedForPhoneCall: Boolean = false
    }
    /**
     * Everything after the file's finish is final: the end of the session, discards, warnings, and the publish (or ONE raw copy
     * kept in waiting storage when the file is not FINALISED and playable). Runs on the caller's thread when nothing had to be
     * waited for, else on the IO dispatcher after [VoipFinishGate.await].
     * The call's alert-budget key goes when this ends, with its notices posted (a session that ends with no notice leaves it too).
     */
    /** Drops the alert-budget key [key] of an app call that ended (idempotent; a newer call's key is left alone). */
    private fun endAppCallKey(key: Long?) {
        if (key != null) CallKeys.end(NoticeRoute.APP, key)
    }
    private fun finishCallEnd(context: Context, c: EndCapture, diagnostics: String?, finishState: FinishState, key: Long?) {
        try {
            finishCallEndNotices(context, c, diagnostics, finishState)
        } finally {
            endAppCallKey(key)
        }
    }

    private fun finishCallEndNotices(context: Context, c: EndCapture, diagnostics: String?, finishState: FinishState) {
        val saf = c.saf
        val neverConnected = c.neverConnected
        val wallRecordedMs = c.wallRecordedMs
        val callPkg = c.callPkg
        val callDirection = c.callDirection
        val unanswered = c.unanswered
        val appLevels = CaptureLevels.parse(diagnostics)
        val captureHealth = CaptureRecoveryLog.split(diagnostics?.let { CaptureLevels.strip(it) }).first
        OrphanRecorderSession.noteSessionEnded(context, saf?.stagingFile)
        c.discardLate?.let { reason ->
            // Before any warning or diagnostic: a call the user asked us to skip is not a one-sided or
            // failed recording, and nothing about it should be reported or kept.
            discardStarted(context, saf, reason, wallRecordedMs, "the ignored caller's app call", app = c.discardApp)
            return
        }
        if (neverConnected) {
            AppLogger.i(TAG, "The app call never connected (call mode did not return, no call-voice player seen; ${wallRecordedMs} ms); discarding the ring, no warning")
            discardStarted(context, saf, VoipOutcome.Reason.NEVER_CONNECTED, wallRecordedMs, "the app call that never connected")
            return
        }
        // The stop is confirmed and the call is kept: the end-of-call Microphone read starts NOW, in parallel. Publishing never waits for it;
        // the verdict joins it later, bounded, and a reading that did not finish, failed, or came back more than 3 s after this moment is none.
        // A deferred finish stamped and started both at the stop (round 6); otherwise this is that same moment.
        val endedAtElapsed = c.endedAtElapsed ?: android.os.SystemClock.elapsedRealtime()
        val endMicRead = c.endMicRead ?: EndMicRead.start(::ioLaunch, { MicPrivacy.readNow(context, "app call end") }, android.os.SystemClock::elapsedRealtime)
        // The capture's own account of how its two sides lined up (read above), written to the APP's log — the
        // same route the carrier path uses — so a report carries it even when the host's ring was
        // not on for the whole call. Issue #41 is diagnosed from this line. Empty from an older host.
        captureHealth
            ?.takeIf { it.isNotBlank() }
            ?.let {
                AppLogger.i(TAG, "App-call capture health: ${runCatching { A11yHealthText.withoutRecorded(it) }.getOrDefault(it)}") // the lines the call-end log carries are not written twice
                // A normal-mode call is new and unproven: its capture health, with the first-second peaks of
                // both sides, also goes to the always-on file.
                if (c.wasNormalMode) CallEndLog.record(context, SafeLine.of(VoipLines.CO_NORMAL_CAPTURE_HEALTH, RecorderHealthText.health(it)))
            }
        val wasNormalMode = c.wasNormalMode
        val answerWaitedOnNormalMode = c.answerWaitedOnNormalMode
        val micContention = MicYield.evidenceIn(captureHealth)
        if (micContention != null) {
            CallEndLog.record(context, SafeLine.of(VoipLines.CO_MIC_CONTENTION, RecorderHealthText.micContention(micContention) ?: RecorderHealthText.skeleton(micContention)))
        }
        val shortNotice = VoipYieldNotice.prepare(context, micContention, saf)

        // Audit #3: the stale-mute verdicts and the mid-call mute note ride on the capture health, which only reaches the
        // debug-gated log; copied to the always-on one so a field report shows them.
        MicMuteWatch.verdictLinesIn(captureHealth).forEach { CallEndLog.record(context, SafeLine.of(VoipLines.CO_MIC_MUTE, RecorderHealthText.mute(it) ?: RecorderHealthText.skeleton(it))) }
        // Quiet runs Android said were pauses, not silencing: the re-takes that were not made (always-on, like the mute ones).
        QuietMicStreak.linesIn(captureHealth).forEach { CallEndLog.record(context, SafeLine.of(VoipLines.CO_MIC_QUIET, RecorderHealthText.quiet(it) ?: RecorderHealthText.skeleton(it))) }
        // The re-takes that were not made because another app captured (G03 §5.3, #390): how often the call app wins the mic.
        com.baba.callvault.server.OtherCaptures.skippedLinesIn(captureHealth).forEach { CallEndLog.record(context, SafeLine.of(VoipLines.CO_MIC_QUIET, RecorderHealthText.quiet(it) ?: RecorderHealthText.skeleton(it))) }
        A11yHealthText.linesIn(captureHealth).forEach { CallEndLog.record(context, SafeLine.of(VoipLines.CO_A11Y, Arg.list(listOf(A11yHealthText.parse(it, packageOf = { uid -> runCatching { context.packageManager.getPackagesForUid(uid)?.firstOrNull() }.getOrNull() }) ?: RecorderHealthText.skeleton(it)), com.baba.callvault.utils.safelog.ListSep.NEWLINE))) } // #522

        // A recording where the far party was never audible is one-sided. Say so now rather than let it
        // be discovered weeks later — the app may have opted out of capture, or this OEM build may not
        // attach calls to our mix; from here the two are indistinguishable.
        // C32: a recorder that died during the call and came back answers from an empty session; it is not asked then,
        // and the recording is said to have stopped early instead of blaming the other app.
        val verdict = VoipDaemonContinuity.atEnd(
            diedAtMs = c.diedAtMs,
            startedAtMs = c.startedAtMs,
            endSeenAtMs = c.callEndedAtMs,
            startHostIsCurrent = c.startHostIsCurrent,
            wallRecordedMs = wallRecordedMs,
            readFarHeard = { c.farHeardRead },
            // Only asked after a death: the staged file's own length (audit #6), null when it cannot be read.
            readEncodedMs = {
                saf?.stagingFile?.takeIf { it.exists() && it.length() > 0L }?.let { f ->
                    runCatching { com.baba.callvault.transcription.AudioDecoder.durationMs(context, android.net.Uri.fromFile(f)) }.getOrNull()
                }
            },
        )   // no service, or an error: assume fine; never cry wolf
        val farHeard = verdict.farHeard
        val daemonDied = verdict.daemonDied
        val recordedMs = verdict.recordedMs
        // What the verdict reads besides the file: both sides' level record, Microphone access (read now, at the end of the call),
        // the call app's own mute spells, the connection and the finish (the recorder confirmed it stopped, or this was not reached).
        val appEvidence = appCallEvidence(context, appLevels, captureHealth, wallRecordedMs ?: 0L, neverConnected, endMicRead, endedAtElapsed, finishState)
        if (daemonDied) {
            kotlin.run {
                val line: SafeLine = VoipDaemonContinuity.deathSafeLine(verdict.diedAfterStartMs, wallRecordedMs, saf?.stagingFile?.takeIf { it.exists() }?.length(), verdict.encodedMs)
                CallEndLog.record(context, line)
            }
            AppLogger.w(TAG, "The recorder died during the app call; the recording stopped early")
            runCatching {
                RecordingNotificationHelper(context)
                    .showErrorNotice(R.string.voip_recorder_died_warning, NoticeRoute.APP)
            }.onFailure { AppLogger.w(TAG, "Could not tell the user the recorder closed during the app call: ${it.message}") }
        }
        if (!daemonDied && c.diedAtMs != null) {
            kotlin.run {
                val line: SafeLine = SafeLine.of(
                    VoipLines.CO_DEATH_NOT_STOPPED_EARLY,
                    verdict.encodedMs?.let { Arg.ms(it) } ?: Arg.line(SafeLine.of(VoipLines.CO_WORD_UNMEASURED)),
                    wallRecordedMs?.let { Arg.ms(it) } ?: Arg.line(SafeLine.of(CallLines.WORD_NULL)),
                )
                CallEndLog.record(context, line)
            }
        }
        // A capture that never started wrote nothing, and "the far party was not heard" is then trivially
        // true — which used to blame the other app ("it blocks capture") for our own failure to open the
        // microphone (vivo, 2026-09-28). Nothing recorded is reported as that, below; not as one-sided.
        val wroteAnything = saf?.stagingFile?.let { it.exists() && it.length() > 0L } ?: true
        // Audit #8: a normal-mode call cannot be held for the answer, so its ringback was recorded. At the end it is
        // thrown away as unanswered only on the full evidence in [VoipAnswerHold.neverAnsweredNormalMode].
        val nearSpeechMs = VoipAnswerHold.nearSpeechMsIn(captureHealth)
        val farProofStore = FarCaptureProof.prefsStore(context)
        val neverAnsweredNormal = wroteAnything && VoipAnswerHold.neverAnsweredNormalMode(
            settingOn = answerWaitedOnNormalMode, viaNormalMode = wasNormalMode, answerSeen = c.answerSeen, farHeard = farHeard,
            daemonDied = daemonDied, captureNormal = CaptureRecoveryLog.callEndLine(diagnostics) == null, recordedMs = recordedMs,
            nearSpeechMs = nearSpeechMs, farProven = callPkg?.let { FarCaptureProof.isProven(farProofStore, it) } == true,
        )
        if (answerWaitedOnNormalMode && wasNormalMode) {
            kotlin.run {
                val line: SafeLine = SafeLine.of(
                    VoipLines.CO_ANSWER_CHECK,
                    Arg.flag(c.answerSeen), Arg.flag(farHeard), Arg.flag(daemonDied),
                    Arg.flag(CaptureRecoveryLog.split(diagnostics).second != null),
                    msOrQuestion(recordedMs), msOrQuestion(nearSpeechMs),
                    Arg.line(
                        SafeLine.of(
                            when {
                                neverAnsweredNormal -> VoipLines.CO_ANSWER_NEVER
                                !farHeard && !c.answerSeen && (nearSpeechMs ?: 0L) >= VoipAnswerHold.NEAR_SPEECH_KEEP_MS -> VoipLines.CO_ANSWER_SPOKE_KEPT
                                else -> VoipLines.CO_ANSWER_KEPT
                            },
                        ),
                    ),
                )
                CallEndLog.record(context, line)
            }
        }
        // What this call proves for the next one: a normal-mode call whose far side the start host measured and heard.
        val proofChange = FarCaptureProof.noteCallEnded(
            farProofStore, callPkg, wasNormalMode, verdict.farMeasured, farHeard,
            nearSpoke = (nearSpeechMs ?: 0L) >= VoipAnswerHold.NEAR_SPEECH_KEEP_MS,
        )
        if (proofChange != FarCaptureProof.Change.NONE) {
            kotlin.run {
                val line: SafeLine = SafeLine.of(
                    VoipLines.CO_FAR_PROOF,
                    callPkg?.let { Arg.pkg(it) } ?: Arg.line(SafeLine.of(VoipLines.ID_UNKNOWN_PKG)),
                    Arg.line(SafeLine.of(farProofWord(proofChange))), Arg.flag(farHeard), msOrQuestion(nearSpeechMs),
                )
                CallEndLog.record(context, line)
            }
        }
        when (VoipAnswerHold.endDiscardReason(unanswered || neverAnsweredNormal, wroteAnything, recordedMs, farHeard)) {
            // Ending while still held means nobody picked up (N17: asked before the short-stub check, which a held
            // call's stopped clock always matches, and before any one-sided warning about a call nobody answered).
            VoipOutcome.Reason.UNANSWERED -> {
                AppLogger.i(TAG, "App call ended before it was answered; discarding the held recording")
                discardStarted(context, saf, VoipOutcome.Reason.UNANSWERED, recordedMs, "the unanswered app call")
                shortNotice?.invoke(false)
                return
            }
            // #68: WhatsApp was back to MODE_NORMAL before the recording opened, and the 0.7 s of mic
            // that followed was reported as the other app blocking capture.
            VoipOutcome.Reason.ENDED_BEFORE_CAPTURE -> {
                AppLogger.i(TAG, "The app call ended before the recording got going (${recordedMs} ms, far side never heard); discarding it, no warning")
                discardStarted(context, saf, VoipOutcome.Reason.ENDED_BEFORE_CAPTURE, recordedMs, "the app call that ended before recording")
                shortNotice?.invoke(false)
                return
            }
            else -> Unit
        }
        if (!wroteAnything) {
            AppLogger.w(TAG, "VoIP capture never started — nothing was recorded (the recorder's reason is logged above)")
            // Review N21: a vivo phone lost 23 app calls this way with no word to the user and no reason in the
            // always-on log. The recorder's reason, when it sent one, goes there; and only a reason on a call long
            // enough to be one is told to the user, as for any miss.
            val reason = VoipStartFailure.reasonOf(captureHealth)
            kotlin.run {
                val line: SafeLine = SafeLine.of(
                    VoipLines.CO_CAPTURE_DID_NOT_START,
                    // The recorder's reason: the typed line of a trusted recorder, else its failure text parsed (class, errno, our frame).
                    c.startFailureLine?.let { Arg.line(it) } ?: reason?.let { RecorderFailureText.parse(it) } ?: Arg.line(SafeLine.of(VoipLines.CO_NO_REASON_FROM_RECORDER)),
                )
                CallEndLog.record(context, line)
            }
            if (VoipMissPolicy.tellStartFailure(reason, recordedMs)) {
                reportMissed(context, R.string.voip_missed_capture_failed, null)
            } else {
                AppLogger.i(TAG, "Not telling the user: ${if (reason == null) "the recorder gave no reason" else "the call was under ${VoipStubPolicy.TOO_SHORT_TO_JUDGE_MS} ms"}")
            }
        } else if (!farHeard) {
            logOneSidedDiagnostics()
            AppLogger.w(TAG, "VoIP recording captured only your side — the far side was never heard (the other app may block capture, or it was silent)")
            // On vivo the far side is silenced by the phone until the user turns on vivo's own "In-app call
            // recording" (Recorder app), so point vivo users to that toggle instead of blaming the app —
            // unless this is overseas firmware, which has no such toggle (see DeviceInfo.vivoInAppRecording).
            val warning = when {
                !DeviceInfo.isVivo() -> R.string.voip_one_sided_warning
                DeviceInfo.isVivoWithoutInAppRecording() -> R.string.voip_one_sided_warning_vivo_overseas
                else -> R.string.voip_one_sided_warning_vivo
            }
            // After a yield (N30) the user was already told the specific reason; two warnings would contradict.
            if (micContention?.let(MicYield::wasYielded) != true) runCatching {
                RecordingNotificationHelper(context)
                    .showErrorNotice(warning, NoticeRoute.APP)
            }.onFailure { AppLogger.w(TAG, "Could not warn about the one-sided recording: ${it.message}") }
        }

        // Publish now, and only now. The recording was written to app-private storage for the whole
        // call, so nothing has been visible in the user's folder until this moment — which is what
        // stops a sync tool uploading a growing or an empty file. See SafHelper.createAudioFile.
        // #560 D2: the published name, resolved ONCE (the template read once, after the stop), its mark on disk before the file is seen.
        val callName = saf?.let { r ->
            r.fileName?.let { AppCallPublishName.atCallEnd(context, AppCallPublishName.resolve(c.finalName(it), AppPreferences(context).getFileNameTemplate()), it, r.displayName) }
        }
        val published: Uri? = saf?.let { result ->
            val staging = result.stagingFile
            val folder = result.folderUri
            val outName = callName
            val mime = result.mimeType
            if (staging == null || (folder == null && !result.waiting) || outName == null || mime == null) {
                AppLogger.e(TAG, "VoIP recording cannot be published: staging details are missing")
                logOutcome(context, VoipOutcome.Reason.STAGING_MISSING, recordedMs, staging?.takeIf { it.exists() }?.length())
                return@let null
            }
            // B1-1: only a file whose finish is final may be deleted as empty, published, or moved as finished. Anything else is ONE
            // raw copy kept in waiting storage (UNFINALISED) for the rescue to finish later: nothing published, nothing deleted.
            val playable = finishState.let { st ->
                (st == FinishState.FINALISED || st == FinishState.UNKNOWN) && staging.exists() && staging.length() > 0L && PlayableFile.check(staging)
            }
            val finalEnough = finishState == FinishState.FINALISED || finishState == FinishState.UNKNOWN
            if (staging.exists() && staging.length() > 0L && VoipFinishGate.decide(finishState, playable) == VoipFinishGate.Action.KEEP_RAW_WAITING) {
                keepRawUnfinished(context, staging, recordedMs, finishState)
                return@let null
            }
            if (!finalEnough) {
                // Empty and not known finished: kept as it is, never deleted (the rescue looks at it later).
                AppLogger.w(TAG, "VoIP capture is empty and its finish is not confirmed; kept, not deleted")
                logOutcome(context, VoipOutcome.Reason.NOT_PUBLISHED, recordedMs, staging.takeIf { it.exists() }?.length())
                return@let null
            }
            if (!staging.exists() || staging.length() == 0L) {
                AppLogger.w(TAG, "VoIP capture produced no audio; nothing to publish")
                logOutcome(context, VoipOutcome.Reason.NO_AUDIO, recordedMs, staging.takeIf { it.exists() }?.length())
                deleteStaged(staging, "the empty app-call capture")
                return@let null
            }
            if (result.waiting) {
                // The folder was not usable when the call started (review N5): kept under its final name, with the
                // after-call steps of a saved call, and saved into a folder once one is usable.
                if (WaitingRecordings.end(context, staging, outName, mime, kind = WaitingRecordings.Kind.APP_CALL)) {
                    keepWaiting(context, staging, outName, mime, recordedMs, farHeard, callDirection, daemonDied, appEvidence, c.marks, c.speakerTurns)
                } else {
                    logOutcome(context, VoipOutcome.Reason.NO_AUDIO, recordedMs, 0L)
                }
                return@let null
            }
            if (folder == null) {
                // Cannot happen: a call not kept for want of a folder always has one (checked above). Logged if it does.
                AppLogger.e(TAG, "VoIP recording has no folder but was not kept to save later; keeping it in staging")
                logOutcome(context, VoipOutcome.Reason.STAGING_MISSING, recordedMs, staging.length())
                return@let null
            }
            val bytes = staging.length()
            // The stop path: the register and the resume token are written non-durably (G16 N8); the call end never adopts.
            val tokenToNote = com.baba.callvault.system.storage.SafPublish.noteCallbacks(staging, durable = false)
            val uri = SafHelper.publishStagedRecording(
                context, folder, outName, mime, staging, com.baba.callvault.system.storage.StagingRegister.Caller.VOIP, durable = false,
                onCreated = tokenToNote, onRenamed = tokenToNote,
            )
            if (uri != null) {
                // Its outcome line follows the minimum-duration check below: one final line per call (N8 rework).
                AppLogger.i(TAG, "Published VoIP recording ($bytes bytes) -> $uri")
                deleteStaged(staging, "the published app-call recording")
            } else {
                // Kept, not deleted: an unpublished recording on internal storage is recoverable and a
                // deleted one is not.
                // The folder was lost during the call (review 2026-11-20): moved into waiting storage, to be saved into
                // whichever folder is usable later. If the move fails it stays in staging for the rescue, as before.
                val adopted = WaitingRecordings.adopt(context, staging, outName, mime, kind = WaitingRecordings.Kind.APP_CALL, finished = false, durable = false)
                if (adopted != null) {
                    AppLogger.e(TAG, "Could not publish the VoIP recording; moved into waiting storage to save later")
                    keepWaiting(context, adopted, outName, mime, recordedMs, farHeard, callDirection, daemonDied, appEvidence, c.marks, c.speakerTurns)
                } else {
                    AppLogger.e(TAG, "Could not publish the VoIP recording; it stays at ${staging.path}")
                    logOutcome(context, VoipOutcome.Reason.NOT_PUBLISHED, recordedMs, bytes)
                }
            }
            uri
        }

        if (published == null) shortNotice?.invoke(false)
        // The Home list reads CallVault's own catalog, not the folder — a file that is never recorded
        // here exists on disk but is invisible in the app. The carrier path does this from
        // RecordingForegroundService, which the VoIP path deliberately does not go through.
        if (saf != null && published != null) {
            val safUri = published
            val name = callName ?: saf.displayName.substringAfterLast('/')
            val outcomeLogged = java.util.concurrent.atomic.AtomicBoolean(false)
            ioLaunch {
                runCatching {
                    val size = SafHelper.fileSize(context, safUri)
                    // The same too-short check the carrier path makes, through the same policy, before
                    // this path's own catalog write. An app call reaches Home by a completely separate
                    // route, so a guard added only over there would leave WhatsApp misdials piling up
                    // for anyone who had turned the setting on.
                    val minSeconds = AppPreferences(context).getMinDurationSeconds()
                    if (minSeconds > 0) {
                        val durationMs = CallEndLog.timedProbe(context, Arg.code(ProbePath.VoIP), name) {
                            AudioDecoder.durationMs(context, safUri)
                        }
                        if (MinDurationPolicy.shouldDiscard(durationMs, minSeconds, DistributionFreeze.active(context))) {
                            AppLogger.i(
                                TAG,
                                "Discarding VoIP '$name': ${durationMs}ms is under the ${minSeconds}s minimum."
                            )
                            outcomeLogged.set(true)
                            shortNotice?.invoke(false)
                            logOutcome(context, VoipOutcome.Reason.TOO_SHORT, durationMs, size)
                            SafHelper.deleteDocument(
                                DocumentFile.fromSingleUri(context, safUri),
                                "the too-short VoIP recording '$name'"
                            )
                            return@runCatching
                        }
                    }
                    outcomeLogged.set(true)
                    shortNotice?.invoke(true)
                    logOutcome(context, VoipOutcome.Reason.SAVED, recordedMs, size.takeIf { it >= 0L }, app = callPkg)
                    // Keep or delete after the call: decided once, here, before the catalog row, so no
                    // sweep can copy or transcribe it in between. A hold that cannot be stored falls back
                    // to keeping, as on the carrier path.
                    val isHeld = AfterCallDecision.tryHold(context, name, safUri, c.codecMime, isVoip = true)
                    try {
                        CallEndLog.record(context, CallEndLog.catalogStart(name, size))
                        val catalogStartedAt = android.os.SystemClock.elapsedRealtime()
                        val catalogFailure =
                            RecordingCatalog.recordLocalReporting(context, name, safUri, size, System.currentTimeMillis(), com.baba.callvault.data.recordings.db.RecordingOrigin.RECORDED)
                        CallEndLog.record(
                            context,
                            CallEndLog.catalogEnd(name, size, android.os.SystemClock.elapsedRealtime() - catalogStartedAt, catalogFailure)
                        )
                        // Marks collected during the call, keyed to the final name — the same rule the
                        // carrier path follows and for the same reason.
                        FlagRepository.save(context, name, c.marks)
                        // Collect the speaker turns the capture just measured, before transcription is
                        // queued and before the details file below — the runner reads them from the
                        // database when it labels segments, and the details file now carries them too
                        // (issue #50), so both must run after this or they would see no turns.
                        //
                        // The capture interleaves L=near, R=far and had that separation all along; it was
                        // simply thrown away at the downmix, so app calls came out with no speaker labels
                        // while carrier calls had them. `outgoing = false`: an app call has no reliable
                        // direction here, and guessing wrong would teach the You/Them mapping the wrong
                        // side, which is worse than leaving the sides neutral. Still false when the
                        // direction is known (BabApps item 113): a stored outgoing=true row is read by
                        // trustedMap's recentOutgoing, which would feed an app call's channels into the
                        // map learned from carrier calls. Needs the owner's decision before it changes.
                        runCatching {
                            SpeakerTurnsRepository.collectAfterCall(context, name, c.speakerTurns, outgoing = false)
                        }.onFailure { AppLogger.w(TAG, "Could not collect VoIP speaker turns: ${it.message}") }
                        // Same details file as the carrier path, derived the same way from the same
                        // final name. `direction` comes out null here and that is correct rather than
                        // lazy: an app call has no reliable direction, and BCR's format already has a
                        // null for a field that cannot be determined. Written after the turns above so
                        // the `callvault` block can carry them (issue #50).
                        run {
                            val parsed = RecordingsRepository.parseName(name)
                            MetadataSidecar.writeIfEnabled(
                                context = context,
                                folderUri = AppPreferences(context).getRecordingFolderUri(),
                                audioName = name,
                                timestampUnixMs = parsed.startedAtMillis ?: System.currentTimeMillis(),
                                packageName = null,
                                direction = VoipDirection.nameToken(callDirection),
                                phoneNumber = parsed.number,
                                contactName = parsed.contactName,
                                durationSecsEncoded = null,
                                // The app call's own stereo puts the near party on the left (channel A) by
                                // construction, so unlike a carrier call this never has to be learned. It is an app call (#560 D12).
                                nearChannel = "A", appCallMix = true,
                            )
                        }
                        // Same order as the carrier path: catalog first, then queue. Not while a keep-or-delete
                        // answer is pending: AfterCallDecision.keep queues it then.
                        if (!isHeld) TranscriptionScheduler.transcribeAfterCallIfEnabled(context, name)
                        // Draw it now rather than when the user opens it, and read the audio's own length once (BabApps #530); this phone has just come
                        // off a call, and they have not asked to wait for anything yet.
                        com.baba.callvault.system.storage.FinishedCallLength.waveformAndLength(context, name, safUri)
                        // SafHelper.fileSize() returns -1 specifically for "unknown" (a provider that can't
                        // report a length right now), never for "empty" — that's 0. The verdict cannot
                        // tell the two apart and would judge a negative size as EMPTY_FILE, so an unknowable
                        // size must never reach it: recording nothing is the safe direction, not guessing.
                        if (size < 0L) {
                            AppLogger.i(TAG, "VoIP file size unknown for '$name' (SAF reported $size); skipping the setup-health write")
                        } else {
                            runCatching {
                                val outcome = appCallOutcome(context, name, size, daemonDied, farHeard, appEvidence, c.lateStart, verdict.farMeasured)
                                SetupHealthStore(context).record(
                                    outcome, System.currentTimeMillis(), name, SetupFingerprint.of(AppPreferences(context)),
                                    callAt = RecordingsRepository.parseName(name).startedAtMillis,
                                )
                                NoticeClearing.afterOutcome(context, NoticeRoute.APP, outcome)
                                // Tell the user the app call was recorded, the same way a carrier call
                                // does. Until now this path said nothing at all: the toast and vibration
                                // hang off RecordingServiceState, which only RecordingForegroundService
                                // drives, and this path deliberately does not go through it. A silent
                                // success is indistinguishable from a silent failure, and the only way to
                                // tell them apart was to go looking for the file days later.
                                //
                                // Only on Verified. Confirming a recording that is empty or one-sided
                                // would be worse than saying nothing — those already raise their own
                                // error notification, and two contradictory signals is not a fix.
                                if (outcome is CallOutcome.Verified) {
                                    RecordingNotificationHelper(context).showRecordingEnded()
                                }
                            }.onFailure { AppLogger.w(TAG, "Could not record setup health for '$name': ${it.message}") }
                        }
                        AppLogger.i(TAG, "VoIP recording catalogued: $name ($size bytes)")
                        // A held call is backed up now only with "Back up waiting calls right away" on; its transcription waits (BabApps #548).
                        AfterCallDecision.routeAtCallEnd(context, safUri, name, c.codecMime, isHeld)
                        // Route the .json details to Drive too (issue #49). The sidecar was written
                        // earlier in this block, so it exists by now. IMMEDIATE only; the sweep handles
                        // DAILY/WEEKLY; no-op if the user did not ask for a details file. The .md transcript
                        // is routed later, from the transcription-complete hook, since it does not exist yet.
                        if (!isHeld || AfterCallDecision.backsUpWhileHeld(context)) StorageRouter.routeSidecar(context, name, MetadataSidecar.sidecarNameFor(name), "application/json")
                    } finally {
                            // Asked last, once the catalog row exists, and in a finally so a step above that
                            // throws can never leave a held recording with no question.
                            if (isHeld) AfterCallDecision.ask(context, name)
                    }
                }.onFailure {
                    AppLogger.e(TAG, "Cataloguing the VoIP recording failed: ${it.message}", it)
                    if (!outcomeLogged.getAndSet(true)) {
                        shortNotice?.invoke(false)
                        logOutcome(context, VoipOutcome.Reason.SAVED_UNCHECKED, recordedMs, null)
                    }
                }
            }
        }
        AppLogger.i(TAG, "VoIP recording stopped (${saf?.uri})")
        // Same check as after a carrier recording: a stuck indicator with nothing recording. See [MicOpAutoHeal].
        MicOpAutoHeal.scheduleAfterCall(context, CheckAfter.VOIP_RECORDING)
    }

    /**
     * An app call kept in waiting storage (review N5 / 2026-11-20) gets the after-call steps a saved one gets, from the
     * same parts: the minimum-duration setting, the marks and speaker turns (only available now), the health card, and
     * its one outcome line. The details file, the keep-or-delete question, the library entry, transcription and the
     * Drive copy follow when it is saved into a folder (WaitingRecordingsWorker).
     */
    private fun keepWaiting(context: Context, file: File, name: String, mime: String, recordedMs: Long?, farHeard: Boolean, direction: RecordingDirection?, daemonDied: Boolean, evidence: AppCallEvidence, marks: List<Long>, turns: String) {
        val size = file.length()
        ioLaunch {
            val kept = runCatching { WaitingCallSteps.atCallEnd(context, file, name, ProbePath.VoIP, outgoingForTurns = false, marks = marks, turns = turns) }
                .onFailure { AppLogger.e(TAG, "After-call steps of the waiting app call failed; keeping it: ${it.message}", it) }
                .getOrDefault(true)
            if (!kept) {
                logOutcome(context, VoipOutcome.Reason.TOO_SHORT, recordedMs, size)
                return@ioLaunch
            }
            logOutcome(context, VoipOutcome.Reason.WAITING_FOR_FOLDER, recordedMs, size)
            runCatching {
                val outcome = appCallOutcome(context, name, size, daemonDied, farHeard, evidence)
                SetupHealthStore(context).record(
                    outcome, System.currentTimeMillis(), name, SetupFingerprint.of(AppPreferences(context)),
                    callAt = RecordingsRepository.parseName(name).startedAtMillis,
                )
                NoticeClearing.afterOutcome(context, NoticeRoute.APP, outcome)
            }.onFailure { AppLogger.w(TAG, "Could not record setup health for the waiting '$name': ${it.message}") }
            WaitingRecordings.ready(
                context, file, mime, WaitingRecordings.Kind.APP_CALL,
                WaitingNote.Extras(isVoip = true, appCallMix = false, direction = VoipDirection.nameToken(direction)),
            )
        }
    }

    /**
     * What an ended app call knew beyond its file (BabApps #432): the level record of both sides, the call app's mute spells, the
     * connection and the finish. Microphone access is NOT read here: this runs before the file is published, which must never wait on
     * the shell. [appCallOutcome] adds that reading afterwards.
     */
    /**
     * The file is not known finished, or does not play (round 3, B2-1). ONE copy: it stays where it is (staging, or the waiting copy it
     * already was), released for the cut-off rescue, which publishes it only when it plays (a trailer written late is then picked
     * up) and otherwise keeps it in waiting storage as unfinished with an honest notice. Nothing is published, moved or deleted here.
     */
    private fun keepRawUnfinished(context: Context, staging: File, recordedMs: Long?, state: FinishState) {
        CallEndLog.record(context, SafeLine.of(VoipLines.CO_NOT_FINISHED_PLAYABLE, Arg.code(state)))
        logOutcome(context, VoipOutcome.Reason.NOT_PUBLISHED, recordedMs, staging.takeIf { it.exists() }?.length())
        CutOffRescueWorker.schedule(context)
    }

    internal fun appCallEvidence(
        context: Context, levels: CaptureLevels?, health: String?, wallMs: Long, neverConnected: Boolean, micRead: EndMicRead, endedAtElapsed: Long,
        finish: FinishState,
    ): AppCallEvidence {
        val endMs = levels?.track?.millis ?: wallMs
        return AppCallEvidence(
            levels = levels,
            muteSpans = MicMuteWatch.spansIn(health, endMs),
            connection = if (neverConnected) Connection.No else Connection.Yes(0L),
            // The recorder's own finish line (BabApps #432, §2d): FINALISED only with mux=ok and eos=ok; none (an older
            // recorder) is UNKNOWN, so the call is Unverified rather than Verified on a guess.
            // The decided finish (round 2, B1-1): FINALISED only on this capture's confirmed line after the gate.
            finish = finish,
            endedAtElapsedMs = endedAtElapsed,
            micRead = micRead,
            // Each side's failed-read stretch (§2d); rule 8 judges the longer one.
            readFaultMs = com.baba.callvault.server.ReadFaultFacts.voipMs(health), captureThreadDied = com.baba.callvault.server.CaptureFaultLines.threadDiedIn(health),
        )
    }

    /**
     * What this app call proved, from the one verdict. One always-on line carries the evidence; a failure the verdict names gets its
     * notice (the lost-side and microphone-off wording is the carrier path's).
     */
    private fun appCallOutcome(
        context: Context, name: String, size: Long, daemonDied: Boolean, farHeard: Boolean, evidence: AppCallEvidence,
        lateStart: Boolean = false, farMeasured: Boolean = true,
    ): CallOutcome {
        // The read was started at the stop and has been running in parallel with the publish; this joins it, bounded. Not finished, failed or
        // cancelled is NO reading (never "allowed"); a reading stamped when it returned, and one past 3 s after the stop is dropped and logged.
        val endMs = evidence.levels?.track?.millis ?: 0L
        val taken = evidence.micRead?.await(MIC_JOIN_MS)
        CallEndLog.record(context, SafeLine.of(VoipLines.CO_END_MIC, Arg.line(EndMicRead.describe(taken, evidence.endedAtElapsedMs))))
        val withMic = if (taken == null) evidence else evidence.withMicReading(taken.state, endMs, taken.takenAtElapsedMs - evidence.endedAtElapsedMs)
        val facts = AppCallVerdict.facts(size, daemonDied, farHeard, withMic, lateStart, farMeasured)
        val outcome = CallVerdict.judge(facts)
        CallEndLog.record(context, SafeLine.of(VoipLines.CO_VERDICT, Arg.recording(name), Arg.line(CallVerdict.evidence(facts, outcome))))
        if (!daemonDied) {
            VerdictNotice.noticeRes(outcome)?.let { res ->
                runCatching { RecordingNotificationHelper(context).showErrorNotice(res, NoticeRoute.APP) }
                    .onFailure { AppLogger.w(TAG, "Could not post the app-call verdict notice: ${it.message}") }
            }
        }
        return outcome
    }

    /** The always-on outcome line of this app call (review N8). Never throws. */
    private fun logOutcome(context: Context, reason: VoipOutcome.Reason, recordedMs: Long? = null, sizeBytes: Long? = null, app: String? = null) {
        // To the decisions file too (G12-A1, design §2.3): every app call's outcome is read there first.
        kotlin.run {
            val line: SafeLine = VoipOutcome.safeLine(reason, recordedMs, sizeBytes, app)
            CallEndLog.decision(context, line)
        }
    }

    /**
     * Throws away a started app-call recording, with its outcome line (review N8). The only place a staged
     * recording is deleted without being published, so no discard goes unrecorded (VoipOutcomeTest guards it).
     */
    private fun discardStarted(context: Context, saf: SafHelper.SafResult?, reason: VoipOutcome.Reason, recordedMs: Long?, what: String, app: String? = null) {
        logOutcome(context, reason, recordedMs, saf?.stagingFile?.takeIf { it.exists() }?.length(), app)
        discardOutput(context, saf, what)
    }

    private fun discardOutput(context: Context, saf: SafHelper.SafResult?, what: String) {
        runCatching { saf?.descriptor?.close() }
        runCatching { saf?.journalFd?.close() } // idempotent: the start already closed it when it ran
        saf?.stagingFile?.let { deleteStaged(it, what) }
        // Written straight to the folder on a build without staging: the document exists and must go.
        saf?.uri?.let { uri ->
            runCatching { SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, uri), what) }
        }
    }

    /** A published or discarded staged recording, with its note (N19). Never throws; a failure is logged. */
    private fun deleteStaged(staged: File, what: String) {
        runCatching { StagingNote.deleteWithNote(staged) }
            .onFailure { AppLogger.w(TAG, "Could not delete the staged file of $what (${staged.name}): ${it.message}") }
            .onSuccess { gone -> if (!gone) AppLogger.w(TAG, "The staged file of $what (${staged.name}) could not be deleted; the rescue sweep will look at it") }
    }

    /**
     * `<timestamp>_voip[_<App>][_<caller>]`. Both extras are best-effort — a VoIP call provides neither
     * a number nor a call-log entry, so an absent app or name simply drops out of the name rather than
     * being guessed at.
     */
    private fun buildFileName(codec: ScrcpyAudioCodec, appLabel: String?, caller: String?): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss.SSSZ", Locale.CANADA).format(Date())
        // The app hangs off the marker ("_voip-Signal") rather than sitting in its own underscore slot.
        // With both in underscore slots, a call with an app but no caller was indistinguishable from one
        // with a caller but no app, and Signal calls lost their app badge because of it.
        val app = appLabel?.takeIf { it.isNotBlank() }?.let { "-${sanitiseForFileName(it)}" } ?: ""
        val who = caller?.takeIf { it.isNotBlank() }?.let { "_$it" } ?: ""
        return "${stamp}_voip$app$who${codec.containerExtension}"   // containerExtension has the dot
    }

    /** A duration with its unit, or `?` when it is not known. */
    private fun msOrQuestion(ms: Long?): Arg = ms?.let { Arg.ms(it) } ?: Arg.line(SafeLine.of(VoipLines.ID_UNKNOWN_PKG))

    /** The far-capture proof's change, as the lower-case word the line always had. */
    private fun farProofWord(change: FarCaptureProof.Change): VoipLines = when (change) {
        FarCaptureProof.Change.NONE -> VoipLines.CO_PROOF_NONE
        FarCaptureProof.Change.PROVEN -> VoipLines.CO_PROOF_PROVEN
        FarCaptureProof.Change.CLEARED -> VoipLines.CO_PROOF_CLEARED
    }

    private fun sanitiseForFileName(s: String) = s.replace(Regex("""[/\\:*?"<>|_\p{Cntrl}]"""), "").trim()
}
