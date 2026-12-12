/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.services.recording.aftercall.AfterCallText
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.system.AppLock
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.updates.CallInProgressGate
import com.baba.callvault.ui.theme.CallVaultTheme
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The keep-or-delete pop-up ("How to ask: Pop-up over the screen"), drawn as an overlay window.
 *
 * A window and not an Activity: from Android 15, holding the overlay permission no longer lets a background
 * app start an activity (it must already show an overlay), and the start fails silently. Adding a
 * `TYPE_APPLICATION_OVERLAY` window is exactly what the permission grants.
 *
 * Back arrives two ways, and both are listened to (#308, BabApps #441): as KEYCODE_BACK on Android 11-15, and on Android 16
 * with targetSdk 36 only as an [OnBackInvokedCallback] on the window's own dispatcher, because predictive back is then on by
 * default and the key is no longer dispatched to the app ("Behavior changes: Apps targeting Android 16 or higher",
 * developer.android.com, "Predictive back"). Where both deliver, [closeUnanswered] acts once: the second finds no window.
 *
 * It stands alone: the notification is not posted while it shows (see [AfterCallDecision.ask]). Closing it by
 * tapping outside or Back is "not now", never an answer, so the waiting questions then move to the notification
 * shade ([closeUnanswered]); so does a window that fails to open. Answers go through the same [AfterCallDecision]
 * functions as the notification. One window for any number of calls: it asks about the OLDEST waiting
 * recording, moves on after an answer, and follows the store, so an answer given in the shade closes it too.
 * It is removed from the window manager on every way out: nothing left to ask, closed, or answered elsewhere.
 *
 * Main thread only; [show] posts itself there.
 */
internal object AfterCallOverlay {

    private const val TAG = "CV:AfterCall"

    private val main = Handler(Looper.getMainLooper())

    /**
     * How long the pop-up may stay aside when only the weaker signs say a call is on (the telephony state or the
     * VoIP recorder flag, with the audio mode normal). Either can get stuck, and the question would then stay
     * hidden until the day-long clock; after this it moves to the notification instead, where nothing is lost (C79).
     * A call audio mode is reliable and keeps the pop-up aside for the whole call.
     */
    internal const val WEAK_EVIDENCE_ASIDE_LIMIT_MS = 3 * 60_000L

    internal fun shouldHandToNotification(asideForMs: Long, audioModeIsCall: Boolean): Boolean =
        !audioModeIsCall && asideForMs >= WEAK_EVIDENCE_ASIDE_LIMIT_MS

    /** How often a shown pop-up checks whether a call has started or ended. */
    private const val CALL_CHECK_MS = 500L

    private var window: Window? = null

    /** Opens the window, or refreshes it when it is already open. Never throws; a failure leaves the notification. */
    fun show(context: Context) {
        val app = context.applicationContext
        main.post {
            runCatching { (window ?: Window(app).also { window = it; it.attach() }).refresh() }
                .onFailure {
                    AppLogger.w(TAG, "Could not show the keep-or-delete pop-up; asking by notification: ${it.message}")
                    // Not closeUnanswered: when the Window itself could not be built there is no window, and the
                    // close-once check would then skip the ask. A failed open asks exactly once, here.
                    close()
                    askByNotification(app)
                }
        }
    }

    /**
     * Whether a call is ringing or under way, by ANY evidence: the telephony state (carrier calls, even when the
     * ringer is on and the audio mode is still normal), the audio mode (app calls) or a VoIP recording (an app call
     * that stays in MODE_NORMAL, like LINE on HyperOS). The same definition the update installer uses, so there is
     * one meaning of "in a call" (C79). Every read fails towards "no call" and the pop-up simply shows.
     */
    internal fun isCallInProgress(context: Context): Boolean {
        val telephony = runCatching { context.getSystemService(TelephonyManager::class.java)?.callState }
            .getOrNull() ?: TelephonyManager.CALL_STATE_IDLE
        val mode = runCatching { context.getSystemService(AudioManager::class.java)?.mode }
            .getOrNull() ?: AudioManager.MODE_NORMAL
        val isVoipRecording = runCatching { VoipRecordingCoordinator.isRecording }.getOrDefault(false)
        return isCallInProgress(telephony, mode, isVoipRecording)
    }

    internal fun isCallInProgress(telephonyState: Int, audioMode: Int, isVoipRecording: Boolean): Boolean =
        !CallInProgressGate.mayInstall(telephonyState, isVoipRecording, audioMode)

    /** Whether the window is up. Main thread. */
    internal val isShowing: Boolean get() = window != null

    /** Removes the window. Safe to call when none is shown. */
    fun close() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { close() }
            return
        }
        window?.detach()
        window = null
    }

    /**
     * Closed without an answer (outside tap, Back by key or by callback, a call that stayed on weak signs, a window that
     * could not come back): the shade asks instead. Once per window: Back can arrive both as a key and as a callback, and
     * an outside tap can race a Back, so a call that finds no window does nothing (L1). Main thread; posts itself there.
     */
    fun closeUnanswered(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { closeUnanswered(context) }
            return
        }
        if (window == null) return
        close()
        askByNotification(context.applicationContext)
    }

    /** Moves the waiting questions to the notification shade. A seam so tests can count the asks. */
    @androidx.annotation.VisibleForTesting
    internal var askByNotification: (Context) -> Unit = { AfterCallDecision.askByNotification(it) }

    /** Finds the dispatcher of the window [View] is in (API 33+). A seam so tests can see what is registered. */
    @androidx.annotation.VisibleForTesting
    internal var backDispatcherOf: (View) -> OnBackInvokedDispatcher? = { view ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) view.findOnBackInvokedDispatcher() else null
    }

    /** Whether the app lock is on; a seam for tests. Read off the main thread (prefs and BiometricManager). */
    @androidx.annotation.VisibleForTesting
    internal var isAppLockOn: (Context) -> Boolean = { AppLock.isEnabled(it) }

    /**
     * The card's text under "Keep this recording?". With the app lock on, the card is drawn outside the app before any unlock, so it
     * names neither the person, the number nor the calling app: "Call · 4:07" (security review 2.5.2, E9). The outcome and backup
     * lines carry no name and stay.
     */
    internal fun subtitleFor(context: Context, held: AfterCallDecisions.Held, appLockOn: Boolean): String =
        listOfNotNull(
            AfterCallText.popupSubtitle(context, held.displayName, AfterCallText.durationOf(context, held), hideWho = appLockOn),
            AfterCallText.detailLines(context, held),
        ).joinToString("\n")

    /** What the shown card says, or null with no card; for tests. Main thread. */
    @androidx.annotation.VisibleForTesting
    internal fun shownSubtitleForTest(): String? = window?.subtitleForTest()

    /** The window's root view while it is on screen, for tests. Main thread. */
    @androidx.annotation.VisibleForTesting
    internal fun rootForTest(): View? = window?.rootForTest()

    /** Whether the last gesture on the window was obscured by another app's window, for tests. Main thread. */
    @androidx.annotation.VisibleForTesting
    internal fun lastGestureObscuredForTest(): Boolean = window?.obscuredForTest() == true

    private class Question(val displayName: String, val subtitle: String)

    /** One shown window: its view, its Compose owners, and the state the card draws. */
    private class Window(private val context: Context) {

        private val windowManager = context.getSystemService(WindowManager::class.java)
        private val owner = OverlayOwner()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var refreshJob: Job? = null

        private var question by mutableStateOf<Question?>(null)
        private var isAnswering by mutableStateOf(false)

        /** When the card last showed a new recording, for the accidental-tap guard. */
        private var shownAtMs = 0L

        /** Held strongly: SharedPreferences keeps listeners only weakly. Called on the main thread. */
        private val storeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }

        /** The last gesture on the card: a Delete under another app's window is refused (security review 2.5.2, L4). */
        private val obscured = ObscuredTouch.Tracker()

        fun subtitleForTest(): String? = question?.subtitle
        fun rootForTest(): View = root
        fun obscuredForTest(): Boolean = obscured.lastGestureObscured

        private val root = object : FrameLayout(context) {
            override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
                obscured.onMotion(event.actionMasked, event.flags)
                return super.dispatchTouchEvent(event)
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    AfterCallOverlay.closeUnanswered(context)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }

        /** Whether [root] is in the window manager right now; it steps out during a call. */
        private var isOnScreen = false

        /** Back on Android 16: registered after each addView, unregistered before each removeView. */
        private val back = BackHook(
            onBack = { AfterCallOverlay.closeUnanswered(context) },
            // Always-on, off the main thread. ATOMIC: a line from detach() still lands after the scope is cancelled there.
            log = { line -> scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) { CallEndLog.record(context, line) } },
        )

        fun attach() {
            val compose = ComposeView(context).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setContent { QuestionCard() }
            }
            root.addView(compose)
            root.setViewTreeLifecycleOwner(owner)
            root.setViewTreeSavedStateRegistryOwner(owner)
            root.setViewTreeViewModelStoreOwner(owner)
            owner.start()
            AfterCallDecisions.registerListener(context, storeListener)
            if (!isInCall()) putOnScreen()
            scope.launch { stepAsideDuringCalls() }
        }

        /**
         * Keeps the card off the screen while a call rings or is under way, phone or app call alike: over the
         * call screen it covered the hang-up button and the keypad (OP9, 2026-11-07), and it would cover an
         * incoming call's answer screen the same way. Back when the call ends, with the tap guard restarted.
         * Read from the telephony state, the audio mode and the VoIP recorder (see [isCallInProgress]); polled.
         */
        private suspend fun stepAsideDuringCalls() {
            var weakAsideSinceMs: Long? = null
            while (true) {
                val inCall = isInCall()
                if (inCall && isOnScreen) {
                    takeOffScreen()
                }
                if (inCall && !isOnScreen) {
                    val now = SystemClock.elapsedRealtime()
                    val modeIsCall = isCallAudioModeNow()
                    weakAsideSinceMs = if (modeIsCall) null else (weakAsideSinceMs ?: now)
                    val since = weakAsideSinceMs
                    if (since != null && shouldHandToNotification(now - since, audioModeIsCall = modeIsCall)) {
                        AppLogger.w(TAG, "Pop-up aside ${(now - since) / 1000} s on telephony/VoIP signs alone with a normal audio mode; asking by notification instead (C79)")
                        AfterCallOverlay.closeUnanswered(context)
                        return
                    }
                } else if (!inCall && !isOnScreen) {
                    weakAsideSinceMs = null
                    val isBack = runCatching { putOnScreen() }
                        .onFailure { AppLogger.w(TAG, "Could not bring the keep-or-delete pop-up back; asking by notification: ${it.message}") }
                        .isSuccess
                    if (!isBack) {
                        AfterCallOverlay.closeUnanswered(context)
                        return
                    }
                }
                delay(CALL_CHECK_MS)
            }
        }

        private fun isInCall(): Boolean = isCallInProgress(context)

        private fun isCallAudioModeNow(): Boolean = runCatching {
            AfterCallPolicy.isCallAudioMode(context.getSystemService(AudioManager::class.java)?.mode ?: AudioManager.MODE_NORMAL)
        }.getOrDefault(false)

        private fun putOnScreen() {
            windowManager.addView(root, layoutParams())
            isOnScreen = true
            back.register(root)
            shownAtMs = SystemClock.elapsedRealtime()
            noteShown()
        }

        /** The card for the current question is on the screen: that is when the question reached the user (C104). */
        private fun noteShown() {
            val name = question?.displayName ?: return
            scope.launch(Dispatchers.IO) {
                runCatching { AfterCallDecisions.markShown(context, name) }
                    .onFailure { AppLogger.w(TAG, "Could not record that the question was shown: ${it.message}") }
            }
        }

        private fun takeOffScreen() {
            back.unregister()
            runCatching { windowManager.removeView(root) }
                .onFailure { AppLogger.w(TAG, "Could not step the keep-or-delete pop-up aside: ${it.message}") }
            isOnScreen = false
        }

        fun detach() {
            back.unregister() // before removeView, and before the scope its log line uses is cancelled
            AfterCallDecisions.unregisterListener(context, storeListener)
            scope.cancel()
            if (isOnScreen) {
                runCatching { windowManager.removeView(root) }
                    .onFailure { AppLogger.w(TAG, "Could not remove the keep-or-delete pop-up: ${it.message}") }
                isOnScreen = false
            }
            owner.stop()
        }

        /** Re-reads which recording to ask about. Only the latest read may land, so a slow one cannot show a stale card. */
        fun refresh() {
            refreshJob?.cancel()
            refreshJob = scope.launch {
                val next = withContext(Dispatchers.IO) {
                    runCatching {
                        AfterCallDecisions.nextToAsk(context)?.let { held ->
                            Question(held.displayName, subtitleFor(context, held, isAppLockOn(context)))
                        }
                    }.getOrNull()
                }
                if (next == null) {
                    AfterCallOverlay.close()
                    return@launch
                }
                if (next.displayName != question?.displayName) shownAtMs = SystemClock.elapsedRealtime()
                question = next
                if (isOnScreen) noteShown()
            }
        }

        private fun answer(displayName: String, keep: Boolean) {
            if (!keep && obscured.lastGestureObscured) {
                ObscuredTouch.refuse(context, ObscuredTouch.Answer.OVERLAY_DELETE)
                return
            }
            if (isAnswering) return
            if (!AfterCallPolicy.acceptsTap(shownAtMs, SystemClock.elapsedRealtime())) return
            isAnswering = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            if (keep) AfterCallDecision.keepAndTell(context, displayName) else AfterCallDecision.delete(context, displayName)
                        }.onFailure { AppLogger.e(TAG, "The pop-up answer could not be applied", it) }
                    }
                } finally {
                    isAnswering = false
                }
                refresh()
            }
        }

        // Not named Content: inside ComposeView.setContent that name resolves to ComposeView's own Content().
        @androidx.compose.runtime.Composable
        private fun QuestionCard() {
            val preferences = remember { AppPreferences(context) }
            val themeMode = remember { preferences.getThemeMode() }
            val dynamicColor = remember { preferences.isDynamicColorEnabled() }
            val darkTheme = when (themeMode) {
                AppPreferences.ThemeMode.LIGHT -> false
                AppPreferences.ThemeMode.DARK -> true
                AppPreferences.ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            CallVaultTheme(darkTheme = darkTheme, dynamicColor = dynamicColor) {
                val shown = question ?: return@CallVaultTheme
                AfterCallQuestionScreen(
                    subtitle = shown.subtitle,
                    isAnswering = isAnswering,
                    onKeep = { answer(shown.displayName, keep = true) },
                    onDelete = { answer(shown.displayName, keep = false) },
                    onDismiss = { AfterCallOverlay.closeUnanswered(context) },
                )
            }
        }

        /**
         * Full screen, so a tap outside the card lands on our dimmed area and closes it; focusable, so Back
         * reaches us. Secure when the app lock forbids screenshots, as the app's own windows are.
         */
        private fun layoutParams(): WindowManager.LayoutParams {
            val secure = AppLock.isEnabled(context) && !AppPreferences(context).isAllowScreenshots()
            @SuppressLint("InlinedApi")
            val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                (if (secure) WindowManager.LayoutParams.FLAG_SECURE else 0)
            return WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT,
            )
        }
    }

    /**
     * The window's Back callback (#308). At most one registration at a time, on the dispatcher of the window the view was
     * added to; a fresh addView (back after a call) has a fresh window, so it registers again. Never throws: a missing or
     * refusing dispatcher leaves the key path, which is logged. Ungated on purpose and free of API 33 types: the callback
     * itself lives in [BackRegistration], which only Android 13+ reaches (NewerApiListenersStayInGatedClassesTest).
     */
    private class BackHook(private val onBack: () -> Unit, private val log: (SafeLine) -> Unit) {
        /** A [BackRegistration] while registered, else null. Typed Any so Android 11-12 never resolve the class. */
        private var registration: Any? = null

        fun register(view: View) {
            if (registration != null) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return // no dispatcher API below 13: the key path is Back
            val dispatcher = runCatching { backDispatcherOf(view) }.getOrNull()
            if (dispatcher == null) {
                log(SafeLine.of(UiLines.OVERLAY_NO_DISPATCHER))
                return
            }
            runCatching { BackRegistration(dispatcher, onBack) }
                .onSuccess { registration = it }
                .onFailure { log(SafeLine.of(UiLines.OVERLAY_BACK_REFUSED, Arg.cls(it))) }
        }

        fun unregister() {
            val held = registration ?: return
            registration = null
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            runCatching { (held as BackRegistration).unregister() }
                .onFailure { log(SafeLine.of(UiLines.OVERLAY_BACK_UNREGISTER_FAILED, Arg.cls(it))) }
        }
    }

    /** One registered Back callback on one window's dispatcher. Registers on construction; throws what the dispatcher throws. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private class BackRegistration(private val dispatcher: OnBackInvokedDispatcher, onBack: () -> Unit) {
        private val callback = OnBackInvokedCallback { onBack() }

        init {
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        }

        fun unregister() = dispatcher.unregisterOnBackInvokedCallback(callback)
    }

    /** The minimum Compose needs from a host that is not an Activity: a lifecycle, saved state, a ViewModel store. */
    private class OverlayOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
        private val registry = LifecycleRegistry(this)
        private val savedState = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry
        override val viewModelStore = ViewModelStore()

        fun start() {
            savedState.performRestore(null)
            registry.currentState = Lifecycle.State.RESUMED
        }

        fun stop() {
            registry.currentState = Lifecycle.State.DESTROYED
            viewModelStore.clear()
        }
    }
}
