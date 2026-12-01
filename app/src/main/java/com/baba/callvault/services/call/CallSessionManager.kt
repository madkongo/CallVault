/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.call

import com.baba.callvault.utils.safelog.templates.SessionLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.system.updates.UpdateReadyNotice
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.CutOffRescueWorker
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.data.settings.ContactFilterRead
import com.baba.callvault.data.settings.FilterRead
import com.baba.callvault.data.health.SetupPrerequisites
import com.baba.callvault.data.health.recordMissedForMissingPrerequisite
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.services.recording.OrphanRecorderSession
import com.baba.callvault.services.recording.OrphanSessionPolicy
import com.baba.callvault.services.recording.RecordingForegroundService
import com.baba.callvault.services.recording.RecordingPolicy
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.services.recording.VoipTelephonyGate
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.NumberMatch
import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.utils.PhoneNumberManager.Companion.normalisePhoneNumber
import com.baba.callvault.utils.RedirectedCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * CallSessionManager role is to receive telephony state changes, determine call session information (like its direction and metadata),
 * and decide how to start the [RecordingForegroundService] based on user preferences and contact filtering.
 *
 * It is implemented as a singleton that should live until the app process itself die.
 */
class CallSessionManager private constructor(context: Context) {

    // Constants accessible globally
    companion object {
        private const val TAG = "CV:CallSessionManager"

        /** How long after IDLE the recorder is checked for an orphaned session; see [handlePhoneState]. */
        private const val ORPHAN_CHECK_AFTER_IDLE_MS = 3_000L

        /** Design §8 A1-5: the lines the debug flood posts when the fault carries no number. */
        private const val DEBUG_FLOOD_LINES = 600L

        // Singleton instance management
        @Volatile
        private var INSTANCE: CallSessionManager? = null

        /**
         * Provides a thread-safe singleton instance of [CallSessionManager].
         * The first call initializes the instance with the provided context, and subsequent calls return the same instance.
         */
        fun getInstance(context: Context): CallSessionManager {
            return INSTANCE ?: synchronized(this) {
                // We use applicationContext so we don't accidentally leak an Activity or Service context, causing memory leaks.
                val safeContext = context.applicationContext
                INSTANCE ?: CallSessionManager(safeContext).also { INSTANCE = it }
            }
        }
    }

    /**
     * Encapsulates properties tied to a current call session.
     * We can verify if a session is active by checking [isSessionActive], which only happens after the first transition from [TelephonyManager.CALL_STATE_IDLE] (no ongoing call).
     */
    private inner class CallSessionState {
        /**
         * Tracks the metadata of the current continuous call session (including direction and phone number).
         * Also handle early initialization of the privileged recorder daemon when enabled in user preferences.
         *
         * **This field is LOCKED on the very first non-IDLE (null) state transition**  Once set, it CANNOT be updated again until [clear] is called.
         * This prevents scenarios like receiving a new RINGING (incoming call) event while
         * already actively handling a call in OFFHOOK (outgoing) from accidentally overwriting the original
         * call direction and metadata.
         * 
         * The only exception is if the original phone number was null/blank and a new non-blank phone number is received for the same direction.
         */
        var currentMetadata: RecordingMetadata? = null
            set(value) {
                // Only allow updating settings when null, or to reset it back to null.
                if (field == null || value == null) {
                    // Save the direction temporarily to survive possible process death while waiting for the user to answer the call.
                    if (value != null) {
                        temporaryCache.save(value.direction)
                    }

                    field = value
                    return
                }

                val isSameCallDirection = field?.direction == value.direction
                // Verification Window: We had nothing, now we have a real number
                val isLateNumberDiscovery = field?.rawPhoneNumber.isNullOrBlank() && !value.rawPhoneNumber.isNullOrBlank()
                // Enrichment Bypass: It's the same number and call direction, just more data
                val isEnrichmentUpdate = field?.rawPhoneNumber == value.rawPhoneNumber && value.isEnriched

                if (isSameCallDirection && (isLateNumberDiscovery || isEnrichmentUpdate) && !wasRecordingServiceStartIntentSend) {
                    // We are in the same direction, but we previously had a blank/unknown number, and now we have a real number! This is part of the
                    // "Verification Window" flow, where we MAY first receive an anonymous/unknown number, then, WE MAY receive a real number within 500ms. In this case,
                    // it's the same call session, we want to allow updating the phone number. The only exception is if we already sent a start intent to
                    // the RecordingForegroundService, in that case we want to keep the original metadata for consistency between the two, even if it's anonymous.
                    field = value
                } else
                {
                    AppLogger.v(TAG, "Attempted to change ongoing session call metadata from ${field?.direction} to ${value.direction}. This is not allowed since the current session is already locked.")
                }
            }

        /**
         * Flag to track whether we've already sent a recording service intent for the current session.
         * This helps prevent duplicate intents in edge dual-call cases.
         */
        var wasRecordingServiceStartIntentSend: Boolean = false

        /** The user's own settings kept this call from being recorded (review C113); it is noted as seen when it ends. */
        var wasDeliberatelySkipped: Boolean = false

        /** Sweep M6: how many of this call's start commands Android refused. */
        var startRefusals: Int = 0

        /** Sweep M6: when (elapsedRealtime) Android took this call's start command; 0 = none taken. */
        var startSentAtMs: Long = 0L

        /** Sweep M6: the one re-send of an unconfirmed start was made. */
        var startResent: Boolean = false

        /** Sweep M6: sends this call's start command again, exactly as first sent; true when Android took it. */
        var lastStart: (() -> Boolean)? = null

        /**
         * What the call's events said about the number (#265): known, withheld, or not read at all. Only ever upgraded
         * ([NumberEvidence.best]) and only before the start intent, like [currentMetadata].
         */
        var numberEvidence: NumberEvidence? = null

        /** The RECORD intent was sent (auto-record); a standby, even one the user later recorded from, is not. */
        var wasAutoRecorded: Boolean = false

        /** A number proven for this call after the start intent (#265, H4); the locked metadata keeps its blank number. */
        var lateNumber: String? = null

        /** The rule that would have skipped this auto-recorded call, from [lateNumber]; carried by the STOP intent. */
        var lateRuleSkip: String? = null

        /**
         * G12-A1: when this process saw the call's first broadcast (epoch ms), for its decision line's `callAt=`; 0 = none yet.
         * Set at the first RINGING or OFFHOOK after an IDLE, reset at every IDLE.
         */
        var callAt: Long = 0L

        /**
         * G12-A1: the decision this call's last decision line said; null = none yet. Set at the write, so a second OFFHOOK on the
         * master-off branch and G06's M6 re-evaluation after a refused start (the same decision) write no second line, while a
         * later OFFHOOK that decides differently (recording switched on mid-call) writes the new one (round 2 L3). Cleared by [clear].
         */
        var lastDecision: CarrierDecision.Code? = null

        /**
         * Indicates whether we are currently in an active call session (i.e., we've seen a non-IDLE state and haven't reset yet).
         * This also means that the [currentMetadata] field is locked until [clear] is called.
         */
        val isSessionActive: Boolean
            get() = currentMetadata != null

        /**
         * Resets all session state properties to their initial values.
         * This should be called when a call ends ([TelephonyManager.CALL_STATE_IDLE]) to ensure no stale data carries over to the next call session.
         */
        fun clear() {
            currentMetadata = null
            wasRecordingServiceStartIntentSend = false
            wasDeliberatelySkipped = false
            startRefusals = 0
            startSentAtMs = 0L
            startResent = false
            lastStart = null
            numberEvidence = null
            wasAutoRecorded = false
            lateNumber = null
            lateRuleSkip = null
            callAt = 0L
            lastDecision = null
            // We clear the temporary cache to prevent any stale data from being used in future sessions
            temporaryCache.clear()
        }
    }

    /**
     * Hold all the information for the current call session. Initialised only once, it can be managed and updated through its methods and properties.
     */
    private val session: CallSessionState = CallSessionState()
    private val appContext: Context = context.applicationContext
    private val preferences = AppPreferences(appContext)

    private val temporaryCache = CallSessionTemporaryCache(appContext)

    // The handler (review C40): an exception nobody caught here used to crash the app at the start or end of a call.
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + CallSessionErrors.handler(appContext))

    init {
        // #469 (R2-M1): the hand-off's call-evidence read repeats on this scope, once a second, until the call's IDLE cancels it.
        // This manager owns the calls' phone state for the process's life; no thread of its own (threading policy).
        com.baba.callvault.services.recording.AppCallMissWatch.sampleEvery = { everyMs, task ->
            val job = managerScope.launch(Dispatchers.IO) {
                while (isActive) {   // cancelled at the call's IDLE
                    delay(everyMs)
                    task.run()
                }
            }
            ({ job.cancel() })
        }
        // #469 (round 4b): the hand-off record on disk is written and cleared off main, on this scope.
        com.baba.callvault.services.recording.AppCallMissWatch.io = { work -> managerScope.launch(Dispatchers.IO) { work() } }
    }

    /**
     * The number the user dialled, from the last [Intent.ACTION_NEW_OUTGOING_CALL], and when it arrived
     * ([SystemClock.elapsedRealtime]). Used when the outgoing call goes off-hook; see [RedirectedCall].
     */
    private var dialled: Pair<String, Long>? = null

    /**
     * Holds a reference to a pending decision [Job] that is scheduled to run after the 500ms verification window when we receive a blank/anonymous number.
     */
    private var sessionJob: Job? = null

    /**
     * The poll that waits for an outgoing call to be answered before starting the recording — see
     * [AnswerWait]. Cancelled by IDLE, so a call that is never picked up records nothing.
     */
    private var answerJob: Job? = null


    init {
        AppLogger.d(TAG, "CallSessionManager initialised")
    }

    // Public API

    /**
     * Keeps the number of an outgoing call as the user dialled it, before a call redirection app (e.g. Google Voice)
     * can replace it with a proxy number. Only an OFFHOOK following within [RedirectedCall.MAX_DIAL_LEAD_MS] uses it.
     *
     * @param number [Intent.EXTRA_PHONE_NUMBER] of the [Intent.ACTION_NEW_OUTGOING_CALL] broadcast.
     */
    @Synchronized
    fun handleNewOutgoingCall(number: String?) {
        dialled = PhoneNumberManager.sanitizeOemNumber(number)?.let { it to SystemClock.elapsedRealtime() }
        // G04-E (#124): a dial opens the window in which "only during calls" may switch Wireless debugging on for this call, and arms at once
        // (design §7.2: the ringback covers it), the same early check a ring gets. Only in that mode; no I/O here.
        com.baba.callvault.integrations.adb.DuringCallsWd.onCallSignal()
        com.baba.callvault.integrations.adb.RecorderRingPing.onCallSignal(appContext, ringing = false)
    }

    /** The dialled number, if it came recently enough to belong to the call going off-hook now. */
    private fun freshDialledNumber(): String? =
        dialled?.takeIf { SystemClock.elapsedRealtime() - it.second <= RedirectedCall.MAX_DIAL_LEAD_MS }?.first

    /**
     * Handles incoming telephony state changes to manage the recording session lifecycle.
     *
     * The process follows these steps:
     * 1. If the received state is IDLE, it means the call has ended. If a session was active, we stop recording and clear the session.
     * 2. If the received state is non-IDLE (RINGING or OFFHOOK), we determinate and lock the call direction (Incoming/Outgoing).
     * 3. When we receive an OFFHOOK state (phone is active) we check the phone number:
     *    - If we receive a state with a null/anonymous phone number, we delay processing by 500ms, this is the "Verification Window".
     *    - If another broadcast containing the real number arrive within 500ms, it takes priority, stops the "Verification Window" and processes immediately.
     *    - If the "Verification Window" expires without receiving a real number, we proceed with the recording using the anonymous number (null).
     *
     * **Call Waiting / Dual-Call Edge Case:**
     * If the user is already in a call and receives a second incoming call (whether accepted or ignored), we might receive
     * a RINGING followed by an OFFHOOK event (even if the user ignore the call! and the OFFHOOK event also contains the ignored phone number).
     * Because of this, we WILL ignore any follow-up OFFHOOK event to prevent editing the current call session metadata with wrong information until we receive a IDLE state.
     * This mean the recording (if started) will capture both calls in a single audio file under the metadata
     * of the initial call. I can't find any reliable way to fix this scenario with the permissions limitations android imposes on us.
     *
     * @param stateString The telephony state string (e.g., [TelephonyManager.EXTRA_STATE_RINGING]).
     * @param phoneNumber The phone number associated with the state change. Could be null, blank, or an OEM anonymous string.
     */
    /**
     * @param numberProven the number came from a broadcast proven to belong to the call the post-boot listener follows
     *   ([BroadcastEpisodes]); only such a number may be attached after the start intent (#265, H3/H4).
     */
    @Synchronized
    fun handlePhoneState(stateString: String, phoneNumber: String?, numberProven: Boolean = false) {
        val receivedCallState = when (stateString) {
            TelephonyManager.EXTRA_STATE_RINGING  -> TelephonyManager.CALL_STATE_RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK  -> TelephonyManager.CALL_STATE_OFFHOOK
            TelephonyManager.EXTRA_STATE_IDLE     -> TelephonyManager.CALL_STATE_IDLE
            else -> return
        }

        AppLogger.i(TAG, "Received new phone state: $stateString (TelephonyManagerINT:$receivedCallState) | Number: ${phoneNumber}")

        // A dialled number belongs to the outgoing call that follows it, never to a ringing call or the next call.
        if (receivedCallState != TelephonyManager.CALL_STATE_OFFHOOK) {
            dialled = null
        }

        // 1. Handle IDLE (Stop, no longer in a call)
        if (receivedCallState == TelephonyManager.CALL_STATE_IDLE) {
            sessionJob?.cancel() // Cancel pending verification window or ongoing session if any
            // G12-A1 (design §2.2): an outgoing call still held for "start when answered" ended unanswered; read before the cancel.
            val endedWhileWaitingForAnswer = answerJob?.isActive == true
            answerJob?.cancel()
            if (endedWhileWaitingForAnswer) {
                CallEndLog.decision(appContext, SafeLine.of(SessionLines.OUTCOME_UNANSWERED_ENDED))
            }
            session.callAt = 0L
            // G04-E (#124): "only during calls" asks for its release check once the quiet time has passed. Memory and a handler post, no I/O.
            com.baba.callvault.integrations.adb.DuringCallsWd.onCallIdle()
            com.baba.callvault.integrations.adb.RecorderRingPing.onCallIdle()
            // Any call's end — even one this process never saw start, because the phone killed and restarted
            // CallVault mid-call — is when a recording that call left behind can be saved (backlog #4).
            CutOffRescueWorker.schedule(appContext)
            // C3: an update install held back by this call is announced as ready (one notice, no install).
            UpdateReadyNotice.onAnyCallEnded(appContext)
            // #469 (M1): an app call handed over at its start, and never proven taken, is judged now that it is over.
            com.baba.callvault.services.recording.AppCallMissWatch.onPhoneIdle(appContext)
            // Round 4b: a hand-off record left by a process that is gone (restarted during the call) is decided now, off main.
            managerScope.launch(Dispatchers.IO) {
                com.baba.callvault.services.recording.AppCallMissWatch.checkLeftover(appContext, atStart = false)
            }
            // The recorder is checked for a session nobody owns: a call this process never saw start (killed and
            // restarted mid-call) left its recording running (C2). A moment later, so our own session's stop (sent
            // below) has claimed it and the audio mode has left the call; and only then is a call-free moment
            // noted, if no call of either kind is still up (a WhatsApp call under this IDLE is not one, Q28).
            OrphanRecorderSession.noteCallEnded(appContext)
            val orphanCheckScheduledAt = System.currentTimeMillis()
            CallEndLog.record(appContext, SafeLine.of(SessionLines.ORPHAN_CHECK_SCHEDULED, Arg.seconds(ORPHAN_CHECK_AFTER_IDLE_MS / 1_000)))
            // Safety net for a process the phone freezes before the 3 s check runs (ColorOS "Hans", OnePlus 9 2026-11-22):
            // WorkManager runs it ~20 s later. Only when something may be orphaned (a cheap binder read, main-thread safe).
            if (OrphanRecorderSession.needsSettling()) {
                CutOffRescueWorker.scheduleCallEndCheck(appContext)
                CallEndLog.record(appContext, SafeLine.of(SessionLines.CALL_END_CHECK_QUEUED, Arg.seconds(CutOffRescueWorker.CALL_END_CHECK_DELAY_MS / 1_000)))
            } else {
                CallEndLog.record(appContext, SafeLine.of(SessionLines.CALL_END_CHECK_NOT_QUEUED))
            }
            managerScope.launch(Dispatchers.IO) {
                delay(ORPHAN_CHECK_AFTER_IDLE_MS)
                CallEndLog.record(appContext, SafeLine.of(SessionLines.ORPHAN_CHECK_RUNNING, Arg.ms(System.currentTimeMillis() - orphanCheckScheduledAt - ORPHAN_CHECK_AFTER_IDLE_MS)))
                runCatching { OrphanRecorderSession.settle(appContext, com.baba.callvault.services.recording.SettleTrigger.PHONE_CALL_ENDED) }
                    .onFailure { AppLogger.e(TAG, "Orphan recorder check after the call failed: ${it.message}", it) }
            }
            // Only trigger stop logic if we were previously in an active session. Prevents redundant stop commands on possible repeated IDLE broadcasts.
            if (session.isSessionActive) {
                AppLogger.d(TAG, "Phone state is now idle (call ended). Sending stop INTENT for ${session.currentMetadata?.direction} call to RecordingForegroundService.")
                // A snapshot of the late number and rule skip rides with the stop (H4); nothing reads the session later.
                val lateNumber = session.lateNumber
                val lateRuleSkip = session.lateRuleSkip
                sendServiceCommand(RecordingForegroundService.ACTION_STOP_RECORDING) { LateRuleSkip.putStopExtras(it, lateNumber, lateRuleSkip) }
                if (session.wasDeliberatelySkipped) noteSkippedCallSeen()
                session.clear()
            }
            return
        }

        // #469 (R2-L1): a RINGING or OFFHOOK after an IDLE opens a new call; a hand-off marker is decided only by its own call's IDLE.
        com.baba.callvault.services.recording.AppCallMissWatch.onPhoneNonIdle(appContext)
        // G12-A1: the call's time for its decision line, from the first broadcast of the call this process saw (a call-waiting
        // second call's broadcasts come while it is set, and keep the first call's).
        if (session.callAt == 0L) session.callAt = System.currentTimeMillis()

        // G04-E (#124): a ring or an off-hook opens the window in which "only during calls" may switch Wireless debugging on, before the ping below.
        com.baba.callvault.integrations.adb.DuringCallsWd.onCallSignal()
        // #411 (design W1-G04 §2.4): a ring asks "can our recorder be reached now?" at once, and a dead one is relaunched now, not at the next tick.
        // No I/O here: the keep-alive's handler starts its own bounded check. Without a live keep-alive there is nothing to ask; it is said.
        val ringing = receivedCallState == TelephonyManager.CALL_STATE_RINGING
        // An off-hook with no ring (an outgoing call, a dialler that sent no dial broadcast) arms the same way in "only during calls".
        val pinged = com.baba.callvault.integrations.adb.RecorderRingPing.onCallSignal(appContext, ringing)
        if (ringing && !pinged) {
            AppLogger.i(TAG, "Ringing: no keep-alive service is running, so no recorder ping at the ring")
        }

        // 2. A carrier call outranks the app-call path.
        // On a ROM where an IMS call reads as MODE_IN_COMMUNICATION, an app-call capture started just
        // before would otherwise keep running right through this phone call — the mode never changes,
        // so the detector's own listener never fires. Only sent when something is actually recording,
        // which also guarantees the service is already up and foreground. See [VoipTelephonyGate].
        //
        // The state alone is not enough to act on: this broadcast fires for app calls too, so an app
        // call would arrive here as OFFHOOK and stop its own recording. Telecom is asked whether the
        // call is actually the carrier's.
        val carrierCallUp = VoipTelephonyGate.managedCallInProgress(appContext)
        // Never for our own Wi-Fi-call recording through the app-call capture (#45): that is this
        // phone call, not an app call to hold.
        if (VoipTelephonyGate.mustStop(receivedCallState, carrierCallUp) &&
            VoipRecordingCoordinator.isRecording &&
            !RecordingForegroundService.isAppMixSession
        ) {
            AppLogger.i(TAG, "Carrier call answered while an app call was recording — stopping it.")
            // From here the phone call is the live call (C1): its beginning is noted now, so the app call's recording,
            // older than it, is never taken for the phone call's own if it is still running when the phone call starts.
            OrphanRecorderSession.noteCallBegan(appContext)
            // Sweep H3: in process and confirmed by a line, never a fire-and-forget service start (see CarrierAnswerAbort).
            com.baba.callvault.services.recording.CarrierAnswerAbort.signal(appContext)
        }

        // When this call began, for telling its own recording from an earlier call's after a process kill (C2). Only
        // a beginning this process saw: a ring, or an off-hook right after a dial. An off-hook with neither is the
        // call already up when the phone restarted CallVault (Q25), and the value the killed process wrote stays.
        // Never while an app call is recorded or its call mode is up (a ring rejected during WhatsApp, Q28).
        if (OrphanSessionPolicy.mayNoteCarrierCallBegan(
                carrierSessionActive = session.isSessionActive,
                ringingOrFreshDial = receivedCallState == TelephonyManager.CALL_STATE_RINGING || freshDialledNumber() != null,
                appCallRecording = VoipRecordingCoordinator.isRecording,
                appCallModeUp = runCatching {
                    appContext.getSystemService(android.media.AudioManager::class.java)?.mode ==
                        android.media.AudioManager.MODE_IN_COMMUNICATION
                }.getOrDefault(false),
            )
        ) {
            OrphanRecorderSession.noteCallBegan(appContext)
        }

        // 3. Launch the Coroutine for RINGING or OFFHOOK
        // Canceling the previous job for the verification window logic
        sessionJob?.cancel()
        sessionJob = managerScope.launch {
            processSessionUpdate(receivedCallState, phoneNumber, numberProven)
        }
    }

    /**
     * Processes the session update logic for RINGING and OFFHOOK states, including metadata parsing, session locking, and handling the verification window for anonymous numbers.
     */
    private suspend fun processSessionUpdate(state: Int, phoneNumber: String?, numberProven: Boolean = false) {
        // 1. Parse the metadata we received by the OS broadcast.
        // A call redirection app (e.g. Google Voice) makes the system report a proxy number for an outgoing call; the
        // number the user dialled came earlier with NEW_OUTGOING_CALL. See [RedirectedCall].
        val handleNumber: String? = PhoneNumberManager.sanitizeOemNumber(phoneNumber)
        val dialledNumber = if (state == TelephonyManager.CALL_STATE_OFFHOOK) freshDialledNumber() else null
        val rawNumber: String? = RedirectedCall.numberAtOffhook(handleNumber, dialledNumber, PhoneNumberUtils::compare)
        if (rawNumber != handleNumber) AppLogger.i(TAG, "Using the dialled number '$rawNumber' from NEW_OUTGOING_CALL; the system gave '$handleNumber'")
        val direction = RecordingDirection.fromCallStateOrNull(state)
        // #265: a missing extra is not a withheld number. The listener of the post-boot window and a phone without the
        // call-log permission never deliver one, and that call was judged as withheld.
        val evidence = NumberEvidence.of(phoneNumber, rawNumber, hasCallLogPermission())

        // After the start intent the call's details are locked (H4): a proven number is kept apart, for the rules.
        if (session.wasRecordingServiceStartIntentSend) {
            withContext(Dispatchers.Main) { resendUnconfirmedStart() }
            if (numberProven && evidence is NumberEvidence.Known) noteLateNumber(evidence)
            return
        }

        // 2. Previous metadata Restoration Logic (survive process death)
        // If the event is OFFHOOK, and we do not have any metadata in the session yet, it might be because the OS killed our process in the RINGING state,
        // this can happen when the user take too long to answer. It could also be the user making an outgoing call (directly goes to OFFHOOK).
        // NOTE: This is prone to very specific race conditions, but we don't have any solutions. In the future I would like to get rid of this whole file and use hidden api to fetch direction and phone numbers with a privileged shell.
        if (state == TelephonyManager.CALL_STATE_OFFHOOK && !session.isSessionActive) {
            val restoredDirection = temporaryCache.restore()
            if (restoredDirection != null) {
                withContext(Dispatchers.Main) {
                    session.currentMetadata = RecordingMetadata(rawNumber, restoredDirection, isDialledNumberChecked = dialledNumber != null)
                    noteEvidence(evidence)
                }
            }
        }

        // 3. Try to save the parsed metadata (step 1) to the session if not already defined / locked.
        if (direction != null) {
            withContext(Dispatchers.Main) {
                // This is automatically locked after the first transition from IDLE. Only allow updating the phone number for the same direction.
                session.currentMetadata = RecordingMetadata(rawNumber, direction, isDialledNumberChecked = dialledNumber != null)
                noteEvidence(evidence)
            }
        }

        // 4. Handle OFFHOOK (now in a call) + The Verification Window (Non-blocking delay)
        if (state == TelephonyManager.CALL_STATE_OFFHOOK) {
            // Handle anonymous and blank numbers (due to double broadcast behavior with one having no number)
            if (rawNumber.isNullOrBlank()) {
                AppLogger.d(TAG, "Number is blank or null. May be a anonymous call. Starting 500ms verification window.")
                delay(500)
                // If rawNumber is still blank after delay, we continue as anonymous. If we receive another broadcast, cancel is called and stop this logic here.
                // Meaning we would restart a new 500ms window.
            }

            // Perform metadata ENRICHMENT
            // This takes the raw metadata and try to populate advanced fields about the phone number.
            val currentMetadata = session.currentMetadata ?: throw IllegalStateException("Current metadata should not be null at this point. There is a logic error in the flow.")
            val enrichedMetadata = RecordingMetadata.enrichMetadata(appContext, currentMetadata)
            val evidenceNow = withContext(Dispatchers.Main) { session.numberEvidence ?: evidence }
            // The rules read the phone's country (a binder call), parse numbers (metadata loaded from the app's assets on
            // first use) and may ask the contacts provider: never on the main thread (#192, checklist 8).
            val autoRecord = withContext(Dispatchers.Default) { shouldAutoRecord(enrichedMetadata, evidenceNow) }

            // Move to the Main thread (sync) to be thread-safe
            withContext(Dispatchers.Main) {
                session.currentMetadata = enrichedMetadata
                evaluateAndStartService(
                    autoRecord.takeIf { session.currentMetadata == enrichedMetadata && session.numberEvidence == evidenceNow },
                )
            }
        }
    }

    /**
     * #265 / H4: a number proven for this call after its start intent. It never rewrites the locked metadata; it is kept
     * in [CallSessionState.lateNumber], and when a rule would have skipped this auto-recorded call, the rule goes to
     * [CallSessionState.lateRuleSkip] for the STOP intent. Runs in the session job, so IDLE cancels it: a number that
     * comes too late for this call never acts.
     */
    private suspend fun noteLateNumber(evidence: NumberEvidence.Known) {
        val base = session.currentMetadata ?: return
        // The same number again (the ring's broadcast, then the answer's) is the same proof: nothing new.
        if (session.lateNumber == evidence.number || base.rawPhoneNumber == evidence.number) return
        if (!base.rawPhoneNumber.isNullOrBlank() || session.lateNumber != null) {
            CallEndLog.record(appContext, SafeLine.of(SessionLines.NUMBER_LATE_IGNORED))
            return
        }
        val lateMetadata = RecordingMetadata.enrichMetadata(
            appContext, base.copy(rawPhoneNumber = evidence.number, standardizedNumber = null, isCrossCountry = false, isEnriched = false),
        )
        val late = withContext(Dispatchers.Default) { shouldAutoRecord(lateMetadata, evidence) }
        withContext(Dispatchers.Main) {
            if (session.currentMetadata != base) return@withContext
            session.lateNumber = evidence.number
            CallEndLog.record(appContext, SafeLine.of(SessionLines.NUMBER_LATE_KEPT))
            val skip = LateRuleSkip.ruleSkip(session.wasAutoRecorded, late) ?: return@withContext
            session.lateRuleSkip = skip
            CallEndLog.record(appContext, LateRuleSkip.waitingLine(skip))
        }
    }

    /** Keeps the most informative number evidence of this call; never changed after the start intent (like the metadata). */
    private fun noteEvidence(evidence: NumberEvidence) {
        if (session.wasRecordingServiceStartIntentSend) return
        session.numberEvidence = NumberEvidence.best(session.numberEvidence, evidence)
    }

    private fun hasCallLogPermission(): Boolean =
        runCatching { PermissionChecks.hasCallLogPermission(appContext) }.getOrDefault(false)

    /**
     * Evaluates user preferences and contact filtering to decide whether to start recording immediately or go to standby mode,
     * then sends the appropriate command to the recording service.
     *
     * @param ruled the rules' answer for the session's metadata, worked out off the main thread; null when the session's
     *   metadata is not the one it was worked out for (a lock refused the update), and it is then worked out here. That
     *   case is not reached in practice (the update is the session's own metadata, enriched, and a refused lock means
     *   the start intent was already sent, which returns above); it is kept so a change there cannot skip the rules.
     */
    private fun evaluateAndStartService(ruled: AutoRecord?) {
        // The master On/Off switch sits above the per-type carrier setting: when the user has turned
        // recording off, do nothing at all — not even the OFFER standby notification.
        val recordingState = preferences.getRecordingState()
        if (!recordingState.isRecordingAllowed) {
            AppLogger.i(TAG, "Master recording switch is $recordingState — not recording this call.")
            // Always on (design §2.2): this branch returns before the start flag, so a second OFFHOOK comes here again; once.
            writeDecision(CarrierDecision.Code.MASTER_OFF, session.currentMetadata?.direction)
            return
        }
        if (session.wasRecordingServiceStartIntentSend) {
            AppLogger.d(TAG, "Current call session has already sent a intent that started RecordingForegroundService. Skipping duplicate intent.")
            return
        }
        val sessionMetadata = session.currentMetadata ?: throw IllegalStateException("Metadata should have been determined by now. There is a logic error.")
        val evidence = session.numberEvidence ?: NumberEvidence.Unknown(NumberEvidence.Why.NOT_YET)
        CallEndLog.record(appContext, SafeLine.of(SessionLines.NUMBER_KIND, Arg.line(evidence.line)))
        val autoRecord = ruled ?: shouldAutoRecord(sessionMetadata, evidence).also {
            CallEndLog.record(appContext, SafeLine.of(SessionLines.RULES_FALLBACK_ON_MAIN))
        }
        // Written once per call: only this evaluation acts (the start-intent flag above stops a second one).
        autoRecord.lines.forEach { CallEndLog.record(appContext, it) }

        // IGNORE is genuinely "do nothing" — note that the OFFER branch is not: it posts a standby
        // notification with a Record button, on every call. Someone who turned phone-call recording
        // off wants silence, not a prompt each time.
        // G12-A1: which branch decided, for the call's one decision line, written after the command below is sent.
        var decided = CarrierDecision.Code.OFFER
        // Sweep M6: the command this call starts with, kept so it can be sent again exactly as it was; null = nothing to send.
        val start: (() -> Boolean)? = when (RecordingPolicy.forCarrierCall(
            carrierEnabled = preferences.isCarrierRecordingEnabled(),
            autoRecord = autoRecord,
        )) {
            RecordingPolicy.CarrierAction.IGNORE -> {
                AppLogger.i(TAG, "Phone-call recording is off — ignoring this ${sessionMetadata.direction} call entirely.")
                decided = CarrierDecision.Code.CALLS_OFF
                null
            }

            RecordingPolicy.CarrierAction.RECORD -> {
                session.wasAutoRecorded = true
                if (session.startRefusals == 0) reportGapIfPrerequisiteMissing(sessionMetadata)
                if (sessionMetadata.direction == RecordingDirection.OUTGOING && preferences.isRecordFromAnswerEnabled()) {
                    // Standby warms the daemon at the dial, exactly as it does for a call that is
                    // offered rather than recorded; the start follows when the far end picks up.
                    AppLogger.i(TAG, "Sending standby INTENT for ${sessionMetadata.direction} call; recording starts when it is answered.")
                    decided = CarrierDecision.Code.RECORD_AT_ANSWER
                    answerJob?.cancel()
                    answerJob = managerScope.launch { startWhenAnswered(sessionMetadata) }
                    ({ sendServiceCommand(RecordingForegroundService.ACTION_STANDBY, sessionMetadata) })
                } else {
                    AppLogger.i(TAG, "Sending start INTENT for ${sessionMetadata.direction} call to RecordingForegroundService.")
                    decided = CarrierDecision.Code.RECORD
                    ({ sendServiceCommand(RecordingForegroundService.ACTION_START_RECORDING, sessionMetadata) })
                }
            }

            RecordingPolicy.CarrierAction.OFFER -> {
                session.wasDeliberatelySkipped = ExcludedCallPolicy.isDeliberateSkip(RecordingPolicy.CarrierAction.OFFER)
                AppLogger.i(TAG, "Sending standby INTENT for ${sessionMetadata.direction} call to RecordingForegroundService.")
                decided = CarrierDecision.Code.OFFER
                ({ sendServiceCommand(RecordingForegroundService.ACTION_STANDBY, sessionMetadata) })
            }

            // #375: the user's own rule skipped this call: the same standby with Record, without the heads-up.
            RecordingPolicy.CarrierAction.OFFER_QUIET -> {
                session.wasDeliberatelySkipped = ExcludedCallPolicy.isDeliberateSkip(RecordingPolicy.CarrierAction.OFFER_QUIET)
                CallEndLog.record(appContext, SafeLine.of(SessionLines.RULE_SKIP_QUIET_STANDBY, CarrierDecision.Rule.wordArg(autoRecord.ruleSkip)))
                decided = CarrierDecision.Code.OFFER_QUIET
                ({
                    sendServiceCommand(RecordingForegroundService.ACTION_STANDBY, sessionMetadata) {
                        it.putExtra(RecordingForegroundService.EXTRA_QUIET_STANDBY, true)
                    }
                })
            }
        }
        maybeFloodAlwaysOnForDebug()
        if (start == null) {
            session.wasRecordingServiceStartIntentSend = true
            writeDecision(decided, sessionMetadata.direction)
            return
        }
        noteStartSent(start, start())
        writeDecision(decided, sessionMetadata.direction, CarrierDecision.Rule.of(autoRecord.ruleSkip))
    }

    /**
     * G12-A1 (design §2.2, N2-087): the call's always-on decision line, with the settings that applied now (memory reads of
     * the prefs this evaluation already holds loaded). One line per call per decision ([CallSessionState.lastDecision]).
     * Main thread: the write is posted to `cv-always-on` ([CallEndLog.decision]).
     */
    private fun writeDecision(code: CarrierDecision.Code, direction: RecordingDirection?, rule: CarrierDecision.Rule? = null) {
        if (session.lastDecision == code) return
        session.lastDecision = code
        val callAt = session.callAt
        val settings = CarrierDecision.Settings.read(preferences)
        CallEndLog.decision(appContext, CarrierDecision.line(code, direction, callAt, settings, rule))
    }

    /**
     * Design §8 run A1-5 (debug builds only): the `always_on_flood=<n>` fault posts n lines (600 when no number) on the main
     * thread at once, so the writer's full queue and its "lines dropped" line can be seen on the emulator.
     */
    private fun maybeFloodAlwaysOnForDebug() {
        if (!com.baba.callvault.BuildConfig.DEBUG) return
        val faults = com.baba.callvault.server.DebugFaults.current()
        if (!faults.has(com.baba.callvault.server.DebugFaults.Fault.ALWAYS_ON_FLOOD)) return
        val n = faults.ms(com.baba.callvault.server.DebugFaults.Fault.ALWAYS_ON_FLOOD).takeIf { it > 0L } ?: DEBUG_FLOOD_LINES
        repeat(n.toInt()) { CallEndLog.record(appContext, SafeLine.of(SessionLines.DEBUG_FLOOD_LINE)) }
    }

    /**
     * Sweep M6: what a start send leaves behind. Taken: the call is locked and the service is expected to confirm. A first
     * refusal: the call stays open so the next phone-state change evaluates and sends once more. A refused re-send: locked, said.
     */
    private fun noteStartSent(start: () -> Boolean, sent: Boolean) {
        session.lastStart = start
        when (StartIntentConfirm.afterSend(sent, session.startRefusals)) {
            StartIntentConfirm.AfterSend.LOCK -> {
                session.startSentAtMs = android.os.SystemClock.elapsedRealtime()
                session.wasRecordingServiceStartIntentSend = true
            }
            StartIntentConfirm.AfterSend.RETRY_ONCE -> {
                session.startRefusals++
                CallEndLog.record(appContext, SafeLine.of(SessionLines.START_REFUSED_RESEND))
            }
            StartIntentConfirm.AfterSend.GIVE_UP -> {
                session.startRefusals++
                session.wasRecordingServiceStartIntentSend = true
                CallEndLog.record(appContext, SafeLine.of(SessionLines.START_REFUSED_GIVE_UP))
            }
        }
    }

    /**
     * Sweep M6: a start Android took but the phone-call service never handled (it died first, or the intent was lost) is sent
     * once more at the next phone-state change of the call. Main thread.
     */
    private fun resendUnconfirmedStart() {
        val start = session.lastStart ?: return
        if (!StartIntentConfirm.resendUnconfirmed(
                sentAtMs = session.startSentAtMs,
                handledAtMs = RecordingForegroundService.lastCallCommandHandledAtMs,
                alreadyResent = session.startResent,
                nowMs = android.os.SystemClock.elapsedRealtime(),
            )
        ) return
        session.startResent = true
        val sent = start()
        CallEndLog.record(
            appContext,
            SafeLine.of(
                SessionLines.START_UNHANDLED_RESENT,
                Arg.ms(StartIntentConfirm.CONFIRM_GRACE_MS),
                Arg.line(SafeLine.of(if (sent) SessionLines.WORD_TAKEN else SessionLines.WORD_REFUSED)),
            ),
        )
        if (sent) session.startSentAtMs = android.os.SystemClock.elapsedRealtime()
    }

    /**
     * Review C113: a call the user's settings kept from being recorded (and not recorded by pressing Record either, which
     * notes it itself) is noted as seen, so the call-log sweep never says "a call was not recorded" for it. Reporting only;
     * wrapped, so a failure here cannot reach the stop that was just sent.
     */
    private fun noteSkippedCallSeen() {
        runCatching { SetupHealthStore(appContext).observeCall(System.currentTimeMillis()) }
            .onFailure { AppLogger.w(TAG, "Could not note the skipped call as seen: ${it.message}") }
    }

    /**
     * Reports, for the status card, when THIS call — one the user expected recorded, per
     * [shouldAutoRecord] — starts with a user-owned prerequisite missing (no recording folder, ADB
     * never paired, Developer options off, or the WRITE_SECURE_SETTINGS grant gone while the daemon is
     * disconnected). Recording this precisely (and separately from the generic call-log gap — see
     * [com.baba.callvault.data.health.SetupHealth.CallMissedNotReady]) means the card names the exact
     * cause instead of the sweep inferring an unexplained failure later, for a call that was never
     * recordable in the first place.
     *
     * Reporting only — never touches the recording path. Wrapped end-to-end so a failure here (a
     * prefs read, a Settings.Global read) can never affect whether the call actually gets recorded:
     * the START_RECORDING intent above is sent regardless, exactly as before this existed. Nothing is
     * recorded here when no prerequisite is missing, OR when the setup has never verified a working
     * call before (see the gate in [recordMissedForMissingPrerequisite]) — both are the normal,
     * non-alarming paths.
     */
    private fun reportGapIfPrerequisiteMissing(metadata: RecordingMetadata) {
        runCatching {
            val missing = SetupPrerequisites.missing(appContext)
            SetupHealthStore(appContext).recordMissedForMissingPrerequisite(
                missing,
                System.currentTimeMillis(),
                metadata.getBestNumber()?.takeIf { it.isNotBlank() }
            )
        }.onFailure { AppLogger.w(TAG, "Could not record setup-health gap: ${it.message}") }
    }

    // Private helpers

    /**
     * Builds and fires an Intent to the [RecordingForegroundService].
     */
    /**
     * Polls the recorder host for the precise call state and sends the start the moment the call is
     * ACTIVE. Every outcome but "still ringing" starts the recording — a host that cannot say, or a
     * wait that runs too long, must not cost the call. See [AnswerWait] for the rule.
     */
    private suspend fun startWhenAnswered(metadata: RecordingMetadata) {
        val startedAt = System.currentTimeMillis()
        var polls = 0
        while (true) {
            val host = RecorderConnection.service
            val dump = withContext(Dispatchers.IO) {
                runCatching { host?.diagnosticDump("call_state", null) }.getOrNull()
            }
            val state: Int? = AnswerWait.parseState(dump)
            val elapsed: Long = System.currentTimeMillis() - startedAt
            polls++
            if (AnswerWait.decide(state, elapsed, hostConnected = host != null) == AnswerWait.Decision.START) {
                val why: AnswerWait.StartWhy = AnswerWait.startWhy(state, elapsed, hostConnected = host != null)
                AppLogger.i(TAG, "Sending start INTENT for ${metadata.direction} call after $polls polls: $why (state=$state, ${elapsed}ms).")
                // Always on (design §2.2): three of the four reasons are unknowns (no host, no state, a wait that ran out).
                val answerLine = SafeLine.of(
                    SessionLines.RECORD_FROM_ANSWER,
                    Arg.count(polls), Arg.line(SafeLine.of(why.line)),
                    state?.let { Arg.status(it) } ?: Arg.line(SafeLine.of(SessionLines.WORD_NULL)),
                    Arg.ms(elapsed),
                )
                CallEndLog.decision(appContext, answerLine)
                // Said in the start itself, so the end of the call never has to ask the live setting whether it connected (BabApps #432).
                val answered = AnswerWait.startedAtAnswer(state, elapsed, hostConnected = host != null)
                sendServiceCommand(RecordingForegroundService.ACTION_START_RECORDING, metadata.copy(startedAtAnswer = answered))
                return
            }
            delay(AnswerWait.POLL_MS)
        }
    }

    private fun sendServiceCommand(action: String, metadata: RecordingMetadata? = null, extras: (Intent) -> Unit = {}) =
        RecordingServiceCommander(appContext).send(action, metadata, extras)

    /**
     * Determines whether the current call session should be automatically recorded based on user preferences.
     */
    private fun shouldAutoRecord(metadata: RecordingMetadata, evidence: NumberEvidence): AutoRecord {
        val rawNumber = metadata.rawPhoneNumber?.trim().orEmpty()
        val normalisedNumber = normalisePhoneNumber(rawNumber)
        // #265: only a number the phone said is withheld is anonymous; an unread one is not (it records).
        val isAnonymous = normalisedNumber.isBlank() && evidence !is NumberEvidence.Unknown
        val unknown = evidence as? NumberEvidence.Unknown
        val notes = mutableListOf<SafeLine>()
        val matcher = numberMatcher()

        when (metadata.direction) {
            RecordingDirection.INCOMING -> {
                if (!preferences.isAutoRecordIncomingEnabled()) {
                    AppLogger.i(TAG, "Auto-record for incoming call is disabled")
                    return AutoRecord(record = false)
                }
                notes += missingRuleInputs()

                if (isAnonymous) {
                    if (preferences.isIgnoreAnonymousIncomingEnabled()) {
                        AppLogger.i(TAG, "Auto-record is ignoring incoming call since it's anonymous.")
                        return AutoRecord(record = false, ruleSkip = AutoRecord.RULE_ANONYMOUS)
                    }
                }
                if (unknown != null && preferences.isIgnoreAnonymousIncomingEnabled()) notes += notApplied(AutoRecord.RULE_ANONYMOUS, unknown)
                if (unknown != null && preferences.isIgnoreCrossCountryIncomingEnabled()) notes += notApplied(AutoRecord.RULE_CROSS_COUNTRY, unknown)

                // An unread number is marked cross-country by the enrichment ("assume the worst"); that is no reading.
                if (unknown == null && metadata.isCrossCountry && preferences.isIgnoreCrossCountryIncomingEnabled()) {
                    AppLogger.i(TAG, "Auto-record is ignoring incoming call since it's cross-country.")
                    return AutoRecord(record = false, ruleSkip = AutoRecord.RULE_CROSS_COUNTRY)
                }

                val contacts = ignoreContact(evidence, RecordingDirection.INCOMING, matcher)
                if (contacts.ignore) {
                    AppLogger.i(TAG, "Auto-record is ignoring incoming call based on contact filtering.")
                    return AutoRecord(record = false, ruleSkip = contactRule(preferences.getIgnoreContactsModeIncoming()), lines = notes + contacts.lines)
                }

                AppLogger.i(TAG, "Auto-record is enabled for this incoming call.")
                return AutoRecord(record = true, lines = notes + contacts.lines)
            }
            RecordingDirection.OUTGOING -> {
                if (!preferences.isAutoRecordOutgoingEnabled()) {
                    AppLogger.i(TAG, "Auto-record for outgoing call is disabled")
                    return AutoRecord(record = false)
                }
                notes += missingRuleInputs()

                if (unknown != null && preferences.isIgnoreCrossCountryOutgoingEnabled()) notes += notApplied(AutoRecord.RULE_CROSS_COUNTRY, unknown)
                if (unknown == null && metadata.isCrossCountry && preferences.isIgnoreCrossCountryOutgoingEnabled()) {
                    AppLogger.i(TAG, "Auto-record is ignoring outgoing call since it's cross-country.")
                    return AutoRecord(record = false, ruleSkip = AutoRecord.RULE_CROSS_COUNTRY)
                }

                val contacts = ignoreContact(evidence, RecordingDirection.OUTGOING, matcher)
                if (contacts.ignore) {
                    AppLogger.i(TAG, "Auto-record is ignoring outgoing call for based on contact filtering.")
                    return AutoRecord(record = false, ruleSkip = contactRule(preferences.getIgnoreContactsModeOutgoing()), lines = notes + contacts.lines)
                }

                AppLogger.i(TAG, "Auto-record is enabled for this outgoing call.")
                return AutoRecord(record = true, lines = notes + contacts.lines)
            }
        }
    }

    /**
     * Determines whether a call from/to a specific phone number should be ignored based on the user's contact filtering preferences.
     */
    /**
     * N2-051: a configured rule whose permission is missing records the call (contacts: no lookup; call log: every
     * number unknown); this names it, once per call, through the acting evaluation's lines.
     */
    private fun missingRuleInputs(): List<SafeLine> =
        runCatching { RuleInputs.missing(appContext).map { SafeLine.of(it.word) } }
            .getOrElse { listOf(SafeLine.of(SessionLines.RULE_INPUTS_UNREADABLE, Arg.cls(it))) }

    private fun notApplied(rule: String, unknown: NumberEvidence.Unknown): SafeLine =
        SafeLine.of(SessionLines.RULE_NOT_APPLIED_NUMBER, CarrierDecision.Rule.wordArg(rule), Arg.line(unknown.line))

    /**
     * The contact filter of [direction], read as ONE unit (G09-A F1). A filter that cannot be read (a wrong-typed mode, or a
     * selected list that is not a list) RECORDS the call and says so; it never skips from a list that read as empty. The
     * distribution freeze (DistributionFreeze) is read by the distributors, not here: nothing new is written on this path.
     */
    private fun ignoreContact(evidence: NumberEvidence, direction: RecordingDirection, matcher: RegionMatcher): ContactIgnoreRule.Decision =
        when (val filter = ContactFilterRead.read(preferences.rawValues(), direction == RecordingDirection.INCOMING)) {
            FilterRead.Unknown -> ContactIgnoreRule.Decision(false, listOf(SafeLine.of(SessionLines.RULE_CONTACT_FILTER_UNREADABLE, Arg.code(direction))))
            is FilterRead.Known -> ignoreContact(
                evidence, filter.value.mode,
                if (filter.value.mode == AppPreferences.IgnoreContactsMode.SELECTED) filter.value.list else emptySet(),
                if (filter.value.mode == AppPreferences.IgnoreContactsMode.ONLY_SELECTED) filter.value.list else emptySet(),
                matcher,
            )
        }

    private fun ignoreContact(
        evidence: NumberEvidence,
        mode: AppPreferences.IgnoreContactsMode,
        ignoredNumbers: Set<String>,
        recordOnlyNumbers: Set<String>,
        matcher: RegionMatcher,
    ): ContactIgnoreRule.Decision {
        val normalisedNumber = (evidence as? NumberEvidence.Known)?.number?.let(::normalisePhoneNumber).orEmpty()
        val decision = ContactIgnoreRule.decide(
            evidence = evidence,
            mode = mode,
            ignoredNumbers = ignoredNumbers,
            isKnownContact = { isSavedContact(normalisedNumber) },
            recordOnlyNumbers = recordOnlyNumbers,
            matcher = matcher.matcher,
        )
        // The region and where it came from go with every line about a match (R3-5): never a number.
        return decision.copy(lines = decision.lines.map { SafeLine.of(SessionLines.LINE_WITH_REGION, Arg.line(it), Arg.region(matcher.region.label)) })
    }

    private fun contactRule(mode: AppPreferences.IgnoreContactsMode): String =
        if (mode == AppPreferences.IgnoreContactsMode.ONLY_SELECTED) AutoRecord.RULE_RECORD_ONLY else AutoRecord.RULE_CONTACTS

    /** The matcher and the region it reads national numbers in, for one call's rules. */
    private class RegionMatcher(val region: HomeRegion, val matcher: ContactIgnoreRule.Matcher)

    /**
     * The number matcher for one evaluation (#192): the asset-loaded library and the home region read now, never cached
     * across calls (a SIM can be swapped). A manager that cannot be built leaves the library null, so every answer is
     * UNSURE (record) with its line, never the old 9-digit tail.
     */
    private fun numberMatcher(): RegionMatcher {
        val manager = runCatching { PhoneNumberManager.getInstance(appContext) }.getOrNull()
        val util = manager?.let { runCatching { it.phoneUtil }.getOrNull() }
        val region = manager?.let { runCatching { it.homeRegion() }.getOrNull() } ?: HomeRegion(null, HomeRegion.Source.NONE)
        return RegionMatcher(region) { listed, caller -> NumberMatch.match(util, listed, caller, region) }
    }

    /**
     * Whether [normalisedNumber] belongs to a saved contact.
     *
     * Only reached in [AppPreferences.IgnoreContactsMode.ALL], and only for a non-blank number —
     * [ContactIgnoreRule] guarantees both. It is allowed to throw; the rule catches it and records the
     * call, because failing to record is the worse of the two mistakes.
     */
    private fun isSavedContact(normalisedNumber: String): Boolean {
        if (!PermissionChecks.hasContactsPermission(appContext)) return false

        val lookupUri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(normalisedNumber)
        )
        val cursor = appContext.contentResolver.query(
            lookupUri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null
        )
        // A contact was found if the cursor has a first row; a null cursor means the provider gave us
        // nothing, which is not a match either.
        return cursor?.use { it.moveToFirst() } ?: false
    }
}
