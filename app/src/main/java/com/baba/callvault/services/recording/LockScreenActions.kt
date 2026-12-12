/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/** The three buttons that end or change a recording; the word every lock-screen line uses for them. */
enum class LockKind { STOP, PAUSE, RESUME }

/** How the unlock step ended; the second word of the lock-screen line. */
enum class UnlockOutcome { DONE, CANCELLED, ERROR, ALREADY_UNLOCKED, TIMED_OUT, TOO_LATE }

/**
 * The lock-screen rule for the recording notification (W3-G13 §2.1-2.3, N2-027): Stop, Pause and Resume, on the carrier
 * and on the app-call notification, need the phone unlocked. Mark and Record stay one tap.
 *
 * - API 31+: the button is built with `setAuthenticationRequired(true)` and Android asks for the unlock itself.
 * - API 30 has no such flag: the button opens [UnlockThenActActivity], which asks for the unlock and only then sends the
 *   action ([EXTRA_VIA_UNLOCK]). A cancelled unlock sends nothing, so nothing is stopped that the user did not ask to stop.
 *
 * A watch that mirrors the notification cannot stop a recording while the phone is locked: that is the rule as decided.
 */
object LockScreenActions {
    /** Set on the service intent of a notification button; the API 30 second fence ([LockedActionFence]) judges it. */
    const val EXTRA_FROM_NOTIFICATION = "com.baba.callvault.extra.FROM_NOTIFICATION"

    /** Set by [UnlockThenActActivity] after the phone was unlocked (or never locked): the platform's own proof. */
    const val EXTRA_VIA_UNLOCK = "com.baba.callvault.extra.VIA_UNLOCK"

    /** The action the trampoline sends on; it is checked against [requiresUnlock] and never takes a class name. */
    const val EXTRA_ACTION = "com.baba.callvault.extra.LOCKED_ACTION"

    private val CARRIER = mapOf(
        RecordingForegroundService.ACTION_STOP_RECORDING to LockKind.STOP,
        RecordingForegroundService.ACTION_PAUSE_RECORDING to LockKind.PAUSE,
        RecordingForegroundService.ACTION_RESUME_RECORDING to LockKind.RESUME,
    )
    private val VOIP = mapOf(
        DaemonKeepAliveService.ACTION_VOIP_STOP to LockKind.STOP,
        DaemonKeepAliveService.ACTION_VOIP_PAUSE to LockKind.PAUSE,
        DaemonKeepAliveService.ACTION_VOIP_RESUME to LockKind.RESUME,
    )

    fun requiresUnlock(action: String?): Boolean = action != null && (CARRIER.containsKey(action) || VOIP.containsKey(action))

    fun kindOf(action: String?): LockKind? = if (action == null) null else CARRIER[action] ?: VOIP[action]

    /** The service that handles [action]: derived from the action, so a trampoline intent can name no other class. */
    internal fun serviceOf(action: String?): Class<*>? = when {
        action == null -> null
        CARRIER.containsKey(action) -> RecordingForegroundService::class.java
        VOIP.containsKey(action) -> DaemonKeepAliveService::class.java
        else -> null
    }

    /** Below API 31 there is no `setAuthenticationRequired`, so the button goes through the unlock step. */
    fun needsTrampoline(sdk: Int): Boolean = sdk < 31

    /**
     * The button's PendingIntent. A request code derived from the action, never shared: under FLAG_UPDATE_CURRENT two
     * actions on one code are one PendingIntent, and tapping Pause could end the recording.
     */
    fun pendingIntent(context: Context, action: String, serviceClass: Class<*>, sdk: Int): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        if (needsTrampoline(sdk) && requiresUnlock(action)) {
            val open = Intent(context, UnlockThenActActivity::class.java).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_ACTION, action)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            return PendingIntent.getActivity(context, action.hashCode(), open, flags)
        }
        val send = Intent(context, serviceClass).apply {
            setPackage(context.packageName)
            this.action = action
            if (requiresUnlock(action)) putExtra(EXTRA_FROM_NOTIFICATION, true)
        }
        return PendingIntent.getService(context, action.hashCode(), send, flags)
    }

    /** A notification button; the six that need the unlock carry the platform flag on API 31+. */
    fun notificationAction(
        context: Context,
        icon: Int,
        title: CharSequence,
        action: String,
        serviceClass: Class<*>,
        sdk: Int = android.os.Build.VERSION.SDK_INT,
    ): NotificationCompat.Action =
        NotificationCompat.Action.Builder(icon, title, pendingIntent(context, action, serviceClass, sdk))
            .setAuthenticationRequired(requiresUnlock(action))
            .build()
}
