/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import com.baba.callvault.ProcessScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.util.concurrent.Executor
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * While the system confirm dialog is open, a call that starts abandons the install session (W3-G17 14.4, N4, M2). Once the dialog is
 * up nothing on our side runs again before the user taps Install, and an install that lands mid-call kills the recording.
 *
 * Nothing is added to the call-start path: the listener exists ONLY while one session id is outstanding, is called on the process
 * scope (never the main looper), and is released on every exit and after [BOUND_MS]. The signal is only a nudge: the call gate
 * is read again, and a false alarm (a mode that is not a call) leaves the confirm alone.
 *
 * The process dying takes the listener with it; then [UpdateInstaller.abandonOwnSessions] at the next tap and the host-side spare
 * (W3-G17 6.2) are the protection.
 */
object UpdateConfirmWatch {

    private const val NONE = Int.MIN_VALUE

    /** How long a confirm is watched: Android drops an untouched session on its own long before. */
    const val BOUND_MS = 30 * 60_000L

    /** Releases a registered listener. */
    internal fun interface Handle { fun close() }

    /** Registers a call-start listener that calls [onSignal] on the process scope. */
    internal fun interface Registrar { fun register(context: Context, onSignal: () -> Unit): Handle }

    private val lock = Any()
    @Volatile private var armedId = NONE
    @Volatile private var abandonedForCall = NONE
    private var handle: Handle? = null
    private var boundJob: Job? = null

    @Volatile internal var registrar: Registrar = SystemRegistrar
    @Volatile internal var verifier: (Context) -> UpdateCallGate.Verdict =
        { UpdateCallGate.readBounded(it, BoundedName.UPDATE_WATCH, UpdateCallGate.BOUND_MS) }
    @Volatile internal var abandoner: (Context, Int) -> Boolean = { context, id ->
        UpdateInstaller.abandon(context, context.packageManager.packageInstaller, id, AbandonPlace.CONFIRM_WATCH) { CallEndLog.record(context, it) }
    }

    /** True while a confirm is being watched (tests). */
    internal fun armedSessionForTest(): Int? = armedId.takeIf { it != NONE }

    /** Whether [sessionId] was abandoned because a call started: its failure status is not a failure to tell the user about. */
    fun wasAbandonedForCall(sessionId: Int): Boolean = sessionId != NONE && abandonedForCall == sessionId

    /** Starts watching [sessionId]; any earlier watch ends. A registration that fails is logged and leaves the host-side spare. */
    fun arm(context: Context, sessionId: Int) {
        val app = context.applicationContext
        synchronized(lock) {
            releaseLocked()
            armedId = sessionId
            handle = runCatching { registrar.register(app) { onSignal(app) } }
                .onFailure { CallEndLog.record(app, SafeLine.of(SystemLines.UPDATE_CONFIRM_WATCH_FAILED, Arg.cls(it))) }
                .getOrNull()
            boundJob = ProcessScope.scope.launch { delay(BOUND_MS); disarmIf(sessionId) }
        }
    }

    /** Ends the watch: a final status arrived, the app was replaced, or the user tapped. */
    fun disarm() = synchronized(lock) { releaseLocked() }

    /** Ends the watch only if it is still on [sessionId] (the bound ran out). */
    internal fun disarmIf(sessionId: Int) = synchronized(lock) { if (armedId == sessionId) releaseLocked() }

    private fun releaseLocked() {
        armedId = NONE
        runCatching { handle?.close() }
        handle = null
        boundJob?.cancel()
        boundJob = null
    }

    /** A listener fired. Runs on the process scope. */
    internal fun onSignal(context: Context) {
        val id = armedId
        if (id == NONE) return
        // A nudge, not a verdict: only a call the gate sees abandons the session. An unknown read abandons too (a held update costs one tap).
        if (verifier(context) == UpdateCallGate.Verdict.FREE) return
        val claimed = synchronized(lock) {
            if (armedId != id) false else { abandonedForCall = id; releaseLocked(); true }
        }
        if (!claimed) return
        abandoner(context, id)
        AppPreferences(context).setPendingUpdateTag(null)
        UpdateNotifications.cancelProgress(context)
        UpdateReadyNotice.forContext(context).noteDeferred()
        CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_CONFIRM_ABANDONED_CALL))
    }

    internal fun forgetForTest() {
        disarm()
        abandonedForCall = NONE
        registrar = SystemRegistrar
        verifier = { UpdateCallGate.readBounded(it, BoundedName.UPDATE_WATCH, UpdateCallGate.BOUND_MS) }
        abandoner = { context, id ->
            UpdateInstaller.abandon(context, context.packageManager.packageInstaller, id, AbandonPlace.CONFIRM_WATCH) { CallEndLog.record(context, it) }
        }
    }

    /** Android 12+: any audio mode but NORMAL (ring, call, communication). Android 11: the telephony call state. */
    private object SystemRegistrar : Registrar {
        override fun register(context: Context, onSignal: () -> Unit): Handle {
            val executor = Executor { task -> ProcessScope.scope.launch { task.run() } }
            if (Build.VERSION.SDK_INT >= 31) {
                val audio = requireNotNull(context.getSystemService(AudioManager::class.java))
                // The API 31 listener lives only in the @RequiresApi class: Android 11 cannot load it (NewerApiListenersStayInGatedClassesTest).
                val subscription = com.baba.callvault.services.recording.ModeChangeSubscription(audio, executor) { mode -> if (mode != AudioManager.MODE_NORMAL) onSignal() }
                return Handle { subscription.cancel() }
            }
            return registerTelephony(context, executor, onSignal)
        }

        // READ_PHONE_STATE may be missing: the SecurityException is the caller's registration failure, logged there.
        @Suppress("DEPRECATION", "MissingPermission")
        private fun registerTelephony(context: Context, executor: Executor, onSignal: () -> Unit): Handle {
            val telephony = requireNotNull(context.getSystemService(TelephonyManager::class.java))
            val listener = object : PhoneStateListener(executor) {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    if (state != TelephonyManager.CALL_STATE_IDLE) onSignal()
                }
            }
            telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            return Handle { telephony.listen(listener, PhoneStateListener.LISTEN_NONE) }
        }
    }
}
