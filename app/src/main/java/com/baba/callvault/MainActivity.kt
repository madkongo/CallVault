/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import com.baba.callvault.services.playback.PlaybackSession
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.data.isAfterCallAskOnOpen
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.lifecycleScope
import com.baba.callvault.ui.common.NewerDataGate
import kotlinx.coroutines.launch
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.ui.screens.WaitlistOnOpen
import com.baba.callvault.ui.screens.WaitlistScreen
import com.baba.callvault.ui.screens.AfterCallWaitingState
import kotlinx.coroutines.withContext
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.system.AppLock
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.ui.navigation.NotificationDestination
import com.baba.callvault.ui.screens.AppLockScreen
import com.baba.callvault.ui.screens.AppLockUi
import com.baba.callvault.ui.screens.appLockUi

/**
 * MainActivity is the single Android Activity entry point for CallVault.
 * This is called when Android want to show the application UI to the user.
 *
 * It attaches the Compose content tree to the window and draws edge-to-edge (the navy background
 * extends behind the transparent system bars), and it holds the app lock — the one piece of state
 * that has to live at the Activity level, because it is about the window rather than about any screen.
 */
class MainActivity : AppCompatActivity() {

    /**
     * Whether the current visit has been authenticated.
     *
     * Reset in [onStop] rather than `onPause`, and this is the load-bearing detail: the biometric
     * prompt is a dialog, so it pauses the activity without stopping it. Clearing this in `onPause`
     * would re-lock the app the instant the prompt appeared and ask again for ever.
     */
    private var isUnlocked by mutableStateOf(false)

    /** Between onStart and onStop: told to [PlaybackSession], which decides what the playback notice may offer. */
    private var isOnScreen = false

    /** Guards against a second prompt while one is already on screen, for the same reason. */
    private var isPrompting = false

    /**
     * Whether a prompt has come back without authenticating, so the manual way back in is worth
     * offering. Observable, because the window is drawn from it.
     *
     * Starts false on every fresh visit, including after a rotation: the lock card is a recovery
     * route, not a greeting, and showing it before the prompt has even been asked for is what made
     * it flash on open.
     */
    private var promptDismissed by mutableStateOf(false)

    /** [AppLock.isEnabled] as observable state, so switching the lock on redraws the root (C76). */
    private var lockEnabled by mutableStateOf(false)

    /**
     * What the notification that opened this visit was about, or [NotificationDestination.None].
     *
     * Observable, because the arrival can happen while the window is already up: a tap on a
     * notification while the app is in the background delivers through [onNewIntent], and a state
     * read from the composition is what turns that into a redraw. Cleared once the tree has acted on
     * it, so one tap navigates once.
     *
     * Held here rather than read from the Intent inside Compose because [AppLock] can stand between
     * the two: a destination that arrives at a locked app has to wait for the unlock rather than be
     * lost to it.
     */
    private var notificationDestination by mutableStateOf(NotificationDestination.None)

    /**
     * A recording this visit was asked to open, or null. Sent by the share target's Open button.
     *
     * Held beside [notificationDestination] and for the same reasons: it can arrive warm as well as
     * cold, and the app lock can stand between the request and the screen that acts on it. A request
     * that arrived at a locked app has to wait for the unlock rather than be lost to it.
     */
    private var openRecording by mutableStateOf<String?>(null)

    /**
     * A transcript this visit was asked to open, or null. Sent by the "transcript ready" notification.
     *
     * Beside [openRecording] rather than folded into it: the two open different screens — that one a
     * recording's own screen, this one the reading view — and a single extra read two ways would need
     * the destination threaded all the way down to Home to decide which.
     */
    private var openTranscript by mutableStateOf<String?>(null)

    /** The waiting-calls list is up (GitHub #94). Saved across a rotation; the rows themselves are read again. */
    private var waitingListOpen by mutableStateOf(false)

    /** Which starts look for waiting calls: every entry into the foreground, not a rotation (see [WaitlistOnOpen]). */
    private val waitlistGate = WaitlistOnOpen()

    /** A look for waiting calls is reading the store; a second trigger meanwhile (resume, focus, unlock) waits for it. */
    private var waitlistLookRunning = false

    /** A trigger (the focus after an unlock) arrived while a look ran: look once more when it ends (review r1 M1). */
    private var waitlistLookAgain = false

    /**
     * The start-screen gate (G17-C): read on IO before the app is drawn. While it reads, nothing is drawn (the window background
     * shows); NEWER draws the "newer data" card instead of the app, so no screen or ViewModel meets a database it cannot read.
     */
    private var schemaGate by mutableStateOf<NewerDataGate.State>(NewerDataGate.State.Checking)

    private fun readSchemaGate() {
        lifecycleScope.launch { schemaGate = NewerDataGate.read(applicationContext) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Cold start. Both of the PendingIntents that use FLAG_ACTIVITY_CLEAR_TOP arrive this way
        // rather than through onNewIntent whenever the Activity is not already on top, because the
        // launch mode is `standard`: CLEAR_TOP with no SINGLE_TOP destroys the existing instance and
        // builds a new one with the new Intent. Both paths are handled; neither can be assumed.
        // C160: only a first creation reads the launch Intent; a recreation (rotation, theme or language
        // switch, process restore) restores what was still waiting, because the Intent keeps the
        // request that was already acted on. C75: the read is guarded against hostile extras.
        applyRequests(LaunchRequests.forCreate(savedInstanceState, intent))
        waitlistGate.onCreate(savedState = savedInstanceState != null, configChange = savedInstanceState?.getBoolean(KEY_CONFIG_RECREATE) == true)
        waitingListOpen = savedInstanceState?.getBoolean(KEY_WAITING_LIST_OPEN) == true
        // "Restart now": a start that came by that route says so in the always-on log (first creation only).
        if (savedInstanceState == null) {
            com.baba.callvault.data.RestoreRestart.noteArrival(applicationContext, intent)
            // A tap on the missed-before-unlock notice says it was seen (N2-019 r4).
            com.baba.callvault.services.boot.MissedNoticeSeen.noteOpened(applicationContext, intent)
        }
        // Carry an unlock across an Activity recreation — see [onSaveInstanceState] for why this is
        // only ever set for a configuration change. Read before setContent so the first composition
        // draws the app rather than the lock screen and then swaps.
        isUnlocked = savedInstanceState?.getBoolean(KEY_IS_UNLOCKED) == true
        // Seeded before setContent so the first composition already reads the real value (C76).
        lockEnabled = AppLock.isEnabled(this)
        enableEdgeToEdge()
        readSchemaGate()
        setContent {
            // Held above the lock swap (C157): the lock surface replaces the app subtree, and without
            // this the open recording, reading view and Settings page are forgotten on every unlock.
            val appState = rememberSaveableStateHolder()
            when (appLockUi(lockEnabled, isUnlocked, promptDismissed)) {
                AppLockUi.APP -> when (val gate = schemaGate) {
                    NewerDataGate.State.Checking -> Unit
                    is NewerDataGate.State.Card -> NewerDataHost(this, gate, onRecheck = ::readSchemaGate)
                    NewerDataGate.State.Usable -> appState.SaveableStateProvider(APP_STATE_KEY) {
                    // The waiting-calls screen covers the app: the app below is hidden from TalkBack while it is up (the Box is
                    // always there, so opening the screen never resets the app's own state).
                    Box(Modifier.fillMaxSize().then(if (waitingListOpen) Modifier.clearAndSetSemantics {} else Modifier), propagateMinConstraints = true) {
                    AppNavigationScreen(
                        notificationDestination = notificationDestination,
                        onNotificationDestinationHandled = {
                            notificationDestination = NotificationDestination.None
                        },
                        openRecording = openRecording,
                        onOpenRecordingHandled = { openRecording = null },
                        openTranscript = openTranscript,
                        onOpenTranscriptHandled = { openTranscript = null }
                    )
                    }
                    if (waitingListOpen) WaitlistScreen(onClose = { waitingListOpen = false })
                    }
                }
                // Background only. The prompt is coming or already up, so there is nothing to act on
                // — drawing the door here is what flashed an "Unlock" card on every open.
                AppLockUi.WAITING -> AppLockScreen(onUnlock = ::promptForUnlock, showDoor = false)
                // A door rather than a blank screen: the prompt can be dismissed, and someone who
                // dismissed it by accident needs a way back in that is not "kill the app".
                AppLockUi.DOOR -> AppLockScreen(onUnlock = ::promptForUnlock, showDoor = true)
            }
        }
    }

    /**
     * Warm delivery: the Activity was already alive and the system handed it a new Intent instead of
     * building one. The debug reminder takes this path (it asks for SINGLE_TOP), and so does any tap
     * that finds the app already on top.
     *
     * [setIntent] is not optional here. Everything that later asks the Activity what it was started
     * with — including a recreation for a rotation — reads `getIntent()`, and without this it would
     * keep answering with the launch Intent from minutes ago.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyRequests(LaunchRequests.fromIntent(intent))
        com.baba.callvault.data.RestoreRestart.noteArrival(applicationContext, intent)
        com.baba.callvault.services.boot.MissedNoticeSeen.noteOpened(applicationContext, intent)
    }

    private fun applyRequests(requests: LaunchRequests) {
        notificationDestination = requests.destination
        openRecording = requests.recording
        openTranscript = requests.transcript
    }

    override fun onStart() {
        super.onStart()
        // First: an app-lock prompt below may open the system's credential screen, which must not count as leaving.
        waitlistGate.onStarted(android.os.SystemClock.elapsedRealtime())
        // A note save that failed earlier (a full disk) is tried again whenever the app comes back (G11-A); non-blocking.
        com.baba.callvault.data.UserWrites.retryPending(this)
        lockEnabled = AppLock.isEnabled(this)
        applySecureFlag()
        if (AppLock.isEnabled(this) && !isUnlocked) promptForUnlock()
        // The playback notice needs to know the app is on screen (GitHub #96, BabApps #536); a call that ended while no listener ran clears its wait.
        isOnScreen = true
        PlaybackSession.setAppState(visible = true, unlocked = isUnlocked)
        PlaybackSession.refreshCallGate()
    }

    override fun onResume() {
        super.onResume()
        // Anchor the recorder daemon whenever the app is opened. Modern Android requires a foreground
        // context to (re)start a foreground service, so we do it here rather than from Application.onCreate.
        // Idempotent — no-op if the keep-alive service is already running.
        //
        // Deliberately NOT behind the lock: recording is the app's job and must not wait on someone
        // being present to authenticate. The lock hides what was said, it does not stop the recorder.
        if (AppPreferences(applicationContext).isPrivilegedTransportSetUp()) {
            DaemonKeepAliveService.start(applicationContext)
        }
        // Look at the battery exemption's state (throttled, off Main) so a user's on or off between recorder connects is seen (BabApps #421).
        com.baba.callvault.system.battery.BatteryAllowList.requestPass(applicationContext)
        // G04-E (#124): "only during calls" asks a refused network again soon after the user is back (the "allow this Wi-Fi" notice lands here). No-op in any other mode.
        com.baba.callvault.integrations.adb.DuringCallsWd.onUserReturned(applicationContext)
        // A listener a hop left open is closed when the app opens, whatever the mode (the keep-alive may be dead; one marker read on IO, nothing when none).
        com.baba.callvault.integrations.adb.DuringCallsWd.requestPairingClose(applicationContext, com.baba.callvault.integrations.adb.PairingRefreshRunner.CloseTrigger.APP_START)
        requestOutgoingCallsPermissionOnce()
        AfterCallWaitingState.isOpen = waitingListOpen
        waitlistGate.onResumed()
        maybeShowWaitingList()
    }

    override fun onPause() {
        // The call-end pop-up is suppressed only while the list is in front of the user (R2-M3).
        AfterCallWaitingState.isOpen = false
        super.onPause()
    }

    /**
     * Looks for waiting calls when this start was an entry into the app ([WaitlistOnOpen]) and the app lock is open; called from
     * onResume, after an unlock, and when the window gets focus (a phone unlocked with the app on top can resume while the keyguard
     * still reads locked: that entry waits for the focus). Opens the screen when every condition of
     * [AfterCallPolicy.shouldShowWaitingOnOpen] holds. The store and the catalog are read off the main thread; the overlay is read,
     * and the decision taken, back on it (the overlay's flag is main-thread only). Each showing and each skip is logged always-on.
     */
    private fun maybeShowWaitingList() {
        if (waitlistLookRunning) {
            waitlistLookAgain = true
            return
        }
        waitlistGate.expired(android.os.SystemClock.elapsedRealtime())?.let { dropped ->
            com.baba.callvault.system.diagnostics.CallEndLog.record(applicationContext, SafeLine.of(CallLines.AFTERCALL_ONOPEN_EXPIRED, Arg.code(dropped), Arg.ms(WaitlistOnOpen.KEYGUARD_WAIT_MS)))
        }
        val entry = waitlistGate.takeCheck(listOpen = waitingListOpen, appLocked = AppLock.isEnabled(this) && !isUnlocked) ?: return
        val app = applicationContext
        val prefs = AppPreferences(app)
        if (!prefs.isAfterCallAskOnOpen()) {
            waitlistGate.onDecided(AfterCallPolicy.OnOpen.OFF, android.os.SystemClock.elapsedRealtime())
            return
        }
        val hasDestination = notificationDestination != NotificationDestination.None || openRecording != null || openTranscript != null
        waitlistLookRunning = true
        lifecycleScope.launch {
            try {
                val waiting = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatchingSuspend {
                        AfterCallDecisions.all(app).filterNot { it.deleteRequested }
                            .count { com.baba.callvault.data.recordings.RecordingCatalog.contains(app, it.displayName) != false }
                    }.onFailure { com.baba.callvault.ui.screens.logReadFailed(app, it) }.getOrNull()
                }
                val keyguard = getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked ?: true
                val reason = if (waiting == null) null else AfterCallPolicy.shouldShowWaitingOnOpen(
                    askOnOpen = prefs.isAfterCallAskOnOpen(), modeIsAsk = prefs.getAfterCallMode() == AppPreferences.AfterCallMode.ASK,
                    wizardDone = prefs.isWizardCompleted(), keyguardLocked = keyguard,
                    callInProgress = com.baba.callvault.ui.screens.AfterCallOverlay.isCallInProgress(app),
                    overlayShowing = com.baba.callvault.ui.screens.AfterCallOverlay.isShowing, waitingCount = waiting,
                    launchHasDestination = hasDestination,
                    snoozed = com.baba.callvault.ui.screens.WaitlistSnooze.isSnoozed(
                        com.baba.callvault.data.AfterCallPrefs.waitlistSnoozeUntilMs(app), System.currentTimeMillis(),
                    ),
                )
                applyWaitlistDecision(reason, entry, waiting ?: 0)
            } finally {
                waitlistLookRunning = false
                if (waitlistLookAgain) {
                    waitlistLookAgain = false
                    if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) maybeShowWaitingList()
                }
            }
        }
    }

    /**
     * Opens the screen or logs why not (every answer but OFF, "nothing waiting" included, so a missing screen can be explained). An
     * unreadable store (null) was logged as a READ failure, is logged here as NONE, and ends the entry: nothing is shown on a guess.
     */
    private fun applyWaitlistDecision(reason: AfterCallPolicy.OnOpen?, entry: WaitlistOnOpen.Entry, waiting: Int) {
        val app = applicationContext
        waitlistGate.onDecided(reason ?: AfterCallPolicy.OnOpen.NONE, android.os.SystemClock.elapsedRealtime())
        when (reason) {
            AfterCallPolicy.OnOpen.SHOW -> {
                waitingListOpen = true
                // Only while resumed: onResume sets it when the app comes back; onPause cleared it already (kt r1 LOW).
                AfterCallWaitingState.isOpen = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                com.baba.callvault.system.diagnostics.CallEndLog.record(app, SafeLine.of(CallLines.AFTERCALL_ONOPEN_SHOWN, Arg.code(entry), Arg.count(waiting)))
            }
            null -> com.baba.callvault.system.diagnostics.CallEndLog.record(app, SafeLine.of(CallLines.AFTERCALL_ONOPEN_SKIPPED, Arg.code(AfterCallPolicy.OnOpen.NONE), Arg.code(entry)))
            AfterCallPolicy.OnOpen.OFF -> Unit
            else -> com.baba.callvault.system.diagnostics.CallEndLog.record(app, SafeLine.of(CallLines.AFTERCALL_ONOPEN_SKIPPED, Arg.code(reason), Arg.code(entry)))
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) maybeShowWaitingList()
    }

    /**
     * Every screen CallVault opens from here (the folder picker, a settings page, a share sheet, a link) goes through this overload,
     * including the Activity Result API's launchers: a return from it is not a new entry into the app ([WaitlistOnOpen]).
     */
    @Deprecated("Overridden only to see that CallVault opened another screen; behaviour unchanged")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        waitlistGate.onOwnScreenLaunched(android.os.SystemClock.elapsedRealtime())
        @Suppress("DEPRECATION")
        super.startActivityForResult(intent, requestCode, options)
    }

    /** The same for an intent sender (a PendingIntent screen, the Activity Result API's StartIntentSenderForResult). */
    @Deprecated("Overridden only to see that CallVault opened another screen; behaviour unchanged")
    override fun startIntentSenderForResult(
        intent: android.content.IntentSender, requestCode: Int, fillInIntent: Intent?, flagsMask: Int, flagsValues: Int, extraFlags: Int, options: Bundle?,
    ) {
        waitlistGate.onOwnScreenLaunched(android.os.SystemClock.elapsedRealtime())
        @Suppress("DEPRECATION")
        super.startIntentSenderForResult(intent, requestCode, fillInIntent, flagsMask, flagsValues, extraFlags, options)
    }

    /**
     * Asks once for [Manifest.permission.PROCESS_OUTGOING_CALLS] (see NewOutgoingCallReceiver), only once the call log is
     * granted: same permission group, so Android grants it without a dialog.
     * https://developer.android.com/guide/topics/permissions/overview#perm-groups
     *
     * Not during setup, whose own permission requests it would collide with, nor over the app-lock prompt.
     */
    private fun requestOutgoingCallsPermissionOnce() {
        val preferences = AppPreferences(applicationContext)
        if (preferences.isOutgoingCallsPermissionAsked() || !preferences.isWizardCompleted()) return
        if (!PermissionChecks.hasCallLogPermission(this) || (AppLock.isEnabled(this) && !isUnlocked)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.PROCESS_OUTGOING_CALLS) == PackageManager.PERMISSION_GRANTED) {
            preferences.markOutgoingCallsPermissionAsked()
            return
        }
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.PROCESS_OUTGOING_CALLS), REQUEST_OUTGOING_CALLS)
    }

    @Deprecated("Only for the one-off request in requestOutgoingCallsPermissionOnce, and to see a permission request return")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // Every permission request (this one and the Activity Result launchers') ends here, between onStart and onResume: the start
        // it came with was a return from CallVault's own request, not an entry ([WaitlistOnOpen]).
        waitlistGate.onOwnScreenResult()
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // An empty result is a cancelled request (another dialog took over): ask again on the next visit.
        if (requestCode == REQUEST_OUTGOING_CALLS && grantResults.isNotEmpty()) {
            AppPreferences(applicationContext).markOutgoingCallsPermissionAsked()
        }
    }

    /**
     * Carries the unlock across an Activity recreation, and ONLY across a recreation.
     *
     * Guarded on [isChangingConfigurations] deliberately. Rotating the phone is not leaving the app,
     * and re-prompting for a fingerprint every time the phone turns in someone's hand is both
     * useless as security and enough to make the lock not worth having. But this same bundle comes
     * back after the process is killed and restored from recents, which very much IS leaving — so
     * nothing is written in that case and [onCreate] reads false, leaving the app locked.
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Requests not yet acted on (for instance waiting behind the lock) outlive the recreation (C160).
        LaunchRequests(notificationDestination, openRecording, openTranscript).writeTo(outState)
        outState.putBoolean(KEY_WAITING_LIST_OPEN, waitingListOpen)
        // Read by the next onCreate: a recreation for a configuration change is not an entry into the app.
        outState.putBoolean(KEY_CONFIG_RECREATE, isChangingConfigurations)
        if (isChangingConfigurations) outState.putBoolean(KEY_IS_UNLOCKED, isUnlocked)
    }

    override fun onStop() {
        super.onStop()
        waitlistGate.onStopped(android.os.SystemClock.elapsedRealtime())
        // Re-lock on the way out, so returning from the recents list asks again — but a rotation is
        // not a way out. Without this guard the recreated Activity's onStart would fire a second
        // biometric prompt before the restored flag above could be of any use.
        if (AppLock.isEnabled(this) && !isChangingConfigurations) {
            isUnlocked = false
            // Cleared with it, so the next visit opens quiet and asks, rather than opening onto a
            // stale door left over from a prompt dismissed last time.
            promptDismissed = false
        }
        // A rotation is not leaving the screen: the notice keeps its state.
        if (!isChangingConfigurations) {
            isOnScreen = false
            PlaybackSession.setAppState(visible = false, unlocked = isUnlocked)
        }
    }

    /**
     * Keeps the window's content out of screenshots and the recents thumbnail.
     *
     * Part of the same setting rather than a second one: a lock that still shows the last transcript
     * as a thumbnail in the app switcher is not a lock, and nobody who wanted the first would decline
     * the second.
     */
    /**
     * Called by the Settings toggle after it has written the preference (C76).
     *
     * The root composition reads [lockEnabled], so the lock takes hold at once instead of at the next
     * restart. Turning it on is done by someone looking at the open app, so this visit counts as
     * authenticated rather than prompting over their own screen; the next visit asks.
     */
    fun onAppLockChanged() {
        lockEnabled = AppLock.isEnabled(this)
        isUnlocked = AppLock.unlockedAfterToggle(lockEnabled, isUnlocked)
        applySecureFlag()
        // The lock was switched while the notice may be up: from now on it hides the name and offers no Play outside the app (design F14).
        PlaybackSession.setAppState(visible = isOnScreen, unlocked = isUnlocked)
        PlaybackSession.republish()
    }

    fun applySecureFlag() {
        // The lock hides content from screenshots and the recents thumbnail — unless the owner has
        // opted to allow screenshots of their own app, which clears the flag (and with it the recents
        // blur, since Android ties the two together). With the lock off, the flag is never set.
        val secure = AppLock.isEnabled(this) && !AppPreferences(this).isAllowScreenshots()
        if (secure) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun promptForUnlock() {
        if (isPrompting) return
        isPrompting = true
        // Asking again hides the door for as long as the prompt is up, so tapping Unlock does not
        // leave the button sitting behind the system sheet.
        promptDismissed = false

        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    isPrompting = false
                    isUnlocked = true
                    PlaybackSession.setAppState(visible = isOnScreen, unlocked = true)
                    // An entry that waited behind the app lock is looked at now (the screen is drawn only inside the unlocked app).
                    maybeShowWaitingList()
                }

                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    // Errors and cancellations both land here, and neither unlocks anything. The
                    // lock screen stays, with its own button, so a mis-tap is recoverable without
                    // this having to tell the two apart.
                    isPrompting = false
                    // This is the ONLY thing that raises the door. Reaching here means the user is
                    // looking at a locked app with no prompt on it, which is the one moment the
                    // button is the difference between getting back in and force-stopping.
                    promptDismissed = true
                }

                override fun onAuthenticationFailed() {
                    // A rejected fingerprint. The prompt is still up and will try again; doing
                    // anything here would only get in its way.
                }
            }
        )

        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(getString(R.string.app_lock_prompt_title))
                .setAllowedAuthenticators(AppLock.allowedAuthenticators())
                .build()
        )
    }

    private companion object {
        /** Survives an Activity recreation only; never written when the process is going away. */
        const val KEY_IS_UNLOCKED = "is_unlocked"
        const val KEY_WAITING_LIST_OPEN = "waiting_list_open"
        const val KEY_CONFIG_RECREATE = "recreated_for_config_change"

        /** Key of the app subtree's saved state while the lock surface is up (C157). */
        const val APP_STATE_KEY = "app_navigation"

        /** Request code of [requestOutgoingCallsPermissionOnce]; its result needs no handling. */
        const val REQUEST_OUTGOING_CALLS = 4401
    }
}
