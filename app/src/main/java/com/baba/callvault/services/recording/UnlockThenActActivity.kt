/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines

/**
 * The API 30 unlock step for the recording notification's Stop, Pause and Resume (W3-G13 §2.1, N2-027). Android 11 has no
 * `setAuthenticationRequired`, so these buttons open this activity instead of their service. It has no screen: it asks the
 * system for the unlock (PIN, pattern or biometric; TalkBack reads it) and only after that sends the action. A cancelled
 * or failed unlock sends nothing, so a recording is never stopped by a tap the user did not finish.
 *
 * Not exported. It carries only an action, never a class: the service is derived from the action ([LockScreenActions.serviceOf]),
 * and an action outside the six is refused. Started in a task of its own (taskAffinity empty, NEW_TASK) so finishing never
 * brings the app's task over the call screen. The action is sent with [LockScreenActions.EXTRA_VIA_UNLOCK] and without
 * [LockScreenActions.EXTRA_FROM_NOTIFICATION], so the services' second fence never refuses what the user just unlocked for.
 *
 * The request is bounded (UnlockFlow.MAX_WAIT_MS, 60 s, a main-thread timer cancelled in onDestroy): a bouncer left behind by
 * the power key or Home may never deliver its cancel, and a later unlock must not stop a call. After the limit nothing is sent.
 *
 * Known limit (📐, the same on API 31+, where Android asks): the action goes to whatever recording is current when the unlock
 * ends, so a call that ended and a new one that began while the unlock screen was up would take the Stop.
 */
class UnlockThenActActivity : Activity() {

    private var action: String? = null
    private var flow: UnlockFlow? = null
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val requested = intent?.getStringExtra(LockScreenActions.EXTRA_ACTION)
        action = requested
        val keyguard = runCatching { getSystemService(KeyguardManager::class.java) }.getOrNull()
        val unlock = UnlockFlow(
            reading = { LockState.read(this) },
            requestUnlock = { ok, cancelled, error -> requestUnlock(keyguard, ok, cancelled, error) },
            send = { sendToService(it) },
            report = { kind, outcome -> AppLogger.i(TAG, SafeLine.of(UiLines.LOCK_UNLOCK_STEP, Arg.code(kind), Arg.code(outcome)).render()) },
            noKeyguard = { AppLogger.w(TAG, SafeLine.of(UiLines.LOCK_UNLOCK_NO_KEYGUARD, Arg.code(it)).render()) },
            sendFailed = { kind, t -> AppLogger.w(TAG, SafeLine.of(UiLines.LOCK_UNLOCK_SEND_FAILED, Arg.code(kind), Arg.cls(t)).render()) },
            finish = { finish() },
            now = { SystemClock.elapsedRealtime() },
            armTimeout = { delay, run -> handler.postDelayed(run, delay) },
        )
        flow = unlock
        if (!unlock.start(requested)) {
            AppLogger.w(TAG, SafeLine.of(UiLines.LOCK_UNLOCK_STEP_NO_ACTION).render())
            finish()
        }
    }

    override fun onDestroy() {
        // Gone with no answer (the user went home, the system reclaimed it): nothing was sent.
        handler.removeCallbacksAndMessages(null)
        flow?.abandoned(action)
        super.onDestroy()
    }

    private fun requestUnlock(km: KeyguardManager?, ok: () -> Unit, cancelled: () -> Unit, error: () -> Unit): Boolean {
        if (km == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return runCatching {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = ok()
                override fun onDismissCancelled() = cancelled()
                override fun onDismissError() = error()
            })
        }.isSuccess
    }

    /** A foreground activity may start the service (the notification tap exemption is not needed). */
    private fun sendToService(action: String): Throwable? {
        val target = LockScreenActions.serviceOf(action) ?: return IllegalArgumentException("no service")
        val send = Intent(this, target).apply {
            setPackage(packageName)
            this.action = action
            putExtra(LockScreenActions.EXTRA_VIA_UNLOCK, true)
        }
        return runCatching { startService(send) }.exceptionOrNull()
    }

    private companion object {
        const val TAG = "CV:UnlockThenAct"
    }
}
