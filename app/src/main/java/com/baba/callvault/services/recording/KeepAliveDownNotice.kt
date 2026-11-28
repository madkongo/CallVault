/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.services.recording

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine

/**
 * N2-018 / #421 (design G07 §2.1): "the keep-alive is down and Android will not start it by itself", posted from OUTSIDE the
 * keep-alive (the app-start refusal after a 15 s settle, a refused retry, the give-up, the backup alarm, the service's own
 * failed startForeground), so the warning does not depend on the thing that is down.
 *
 * The notice carries the prevention: **Restart now** is a notification action, which is a foreground-start exemption, so one
 * tap brings the keep-alive back whatever the battery setting; **Allow in background** opens the system's own prompt, so the
 * user's battery choice stays theirs (#421). Nothing here starts anything by itself.
 *
 * One message per cause (M3): while 4733 (a call was lost to a refused start) is up, 4741 is not posted; the commander
 * cancels 4741 when it posts 4733. Every decision is one always-on line, with no names, numbers or exception text.
 * [evaluateAndPost] does binder and prefs work: it runs on the keep-alive worker ([KeepAliveStartLog.worker]) or a
 * WorkManager thread, never on main.
 */
internal object KeepAliveDownNotice {

    private const val TAG = "CV:KeepAliveDown"

    /** The notification id (AIDL-SLOTS.md: 4741); listed in [SilentFailureNotifier.ALL_IDS]. */
    const val ID = SilentFailureNotifier.ID_KEEPALIVE_DOWN

    /** The Restart now action: a plain start of the keep-alive, handled in its onStartCommand. */
    const val ACTION_RESTART_FROM_NOTICE = "com.baba.callvault.KEEPALIVE_RESTART_FROM_NOTICE"

    private const val REQUEST_RESTART = 4741
    private const val REQUEST_ALLOW = 47411

    enum class Trigger(val key: String) {
        APP_START("app-start"),
        RETRY("retry"),
        GAVE_UP("gave-up"),
        BACKUP_ALARM("backup-alarm"),
        START_FOREGROUND_FAILED("start-foreground-failed"),
        BACKUP_NOT_ARMED("backup-not-armed"),
    }

    /** Test hook: runs right after 4741 was handed to the system, where a concurrent 4733 post can land. */
    @Volatile internal var afterPostForTest: (() -> Unit)? = null

    enum class Decision { POST, NOT_NEEDED_RUNNING, STOPPED, SETUP_NOT_DONE, CALL_NOTICE_UP }

    /**
     * The §2.1 table. [stopped] is false when unreadable (the start path reads it the same way). [setupDone] null (unreadable)
     * posts: the keep-alive is known down, so the user is told rather than left with nothing. [callNoticeUp] null (the
     * active-notification read failed) posts: at worst both notices show, never neither. A failed startForeground posts even
     * though the dying instance has not cleared isRunning yet.
     */
    fun decide(trigger: Trigger, running: Boolean, stopped: Boolean, setupDone: Boolean?, callNoticeUp: Boolean?): Decision = when {
        stopped -> Decision.STOPPED
        setupDone == false -> Decision.SETUP_NOT_DONE
        running && trigger != Trigger.START_FOREGROUND_FAILED -> Decision.NOT_NEEDED_RUNNING
        callNoticeUp == true -> Decision.CALL_NOTICE_UP
        else -> Decision.POST
    }

    /** The Restart now action, shared with 4733 so both notices restart the same way. */
    fun restartIntent(context: Context): PendingIntent = PendingIntent.getForegroundService(
        context,
        REQUEST_RESTART,
        Intent(context, DaemonKeepAliveService::class.java).setAction(ACTION_RESTART_FROM_NOTICE),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun allowIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_ALLOW,
        ForegroundStartGuard.bestBatteryIntent(context),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Reads the live state, decides, posts or clears, and writes one always-on line. Worker thread only. */
    fun evaluateAndPost(context: Context, trigger: Trigger): Decision {
        val app = context.applicationContext ?: context
        val prefs = runCatching { AppPreferences(app) }.getOrNull()
        val stopped = runCatching { prefs!!.getRecordingState() == RecordingState.STOPPED }.getOrDefault(false)
        val setupDone = runCatching {
            KeepAlivePolicy.shouldStartAtAppStart(prefs!!.getPrivilegedMode(), prefs.isPrivilegedTransportSetUp())
        }.getOrNull()
        val running = DaemonKeepAliveService.isRunning
        val callNoticeUp = if (stopped || running || setupDone == false) false else refusedCallNoticeUp(app)
        val decision = decide(trigger, running, stopped, setupDone, callNoticeUp)
        val at = "trigger=${trigger.key}"
        when (decision) {
            Decision.STOPPED -> { clear(app); log(app, "keepalive-down notice: not posted, recording is stopped ($at)") }
            Decision.SETUP_NOT_DONE -> log(app, "keepalive-down notice: not posted, setup is not finished ($at)")
            Decision.NOT_NEEDED_RUNNING -> log(app, "keepalive-down notice: not needed, started meanwhile ($at)")
            Decision.CALL_NOTICE_UP -> log(app, "keepalive-down notice: not posted, the refused-call notice 4733 is up and says it ($at)")
            Decision.POST -> post(app, trigger, setupDone, callNoticeUp)
        }
        return decision
    }

    private fun post(app: Context, trigger: Trigger, setupDone: Boolean?, callNoticeUp: Boolean?) {
        val exempt = KeepAliveAppStartGate.exemptNow(app)
        val exemptText = when (exempt) {
            true -> if (trigger == Trigger.RETRY || trigger == Trigger.BACKUP_ALARM) "true (unexpected)" else "true"
            false -> "false"
            null -> "unknown"
        }
        val unknowns = buildString {
            if (setupDone == null) append(" setup=unknown")
            if (callNoticeUp == null) append(" refusedCallNotice=unknown")
            KeepAliveBackupAlarm.armFailure(app)?.let { append(" backupAlarm=not-armed($it)") }
        }
        val shown = runCatching {
            SilentFailureNotifier.warnKeepAliveDown(app, exempt, restartIntent(app), allowIntent(app))
        }.getOrElse { AppLogger.w(TAG, "Could not post the keep-alive-down notice: ${it.javaClass.simpleName}"); false }
        if (shown) {
            log(app, "keepalive-down notice: posted trigger=${trigger.key} exempt=$exemptText$unknowns")
            afterPostForTest?.invoke()
            // One message per cause (Kotlin LOW 1): 4733 can be posted between the check above and this post; look again.
            if (refusedCallNoticeUp(app) == true) {
                clear(app)
                log(app, "keepalive-down notice: taken down again, 4733 appeared while posting and says it (trigger=${trigger.key})")
            }
        } else {
            val reason = if (runCatching { PermissionChecks.hasNotificationPermission(app) }.getOrDefault(false)) "NotifyFailed" else "NotificationsOff"
            log(app, "keepalive-down notice: NOT shown ($reason) trigger=${trigger.key} exempt=$exemptText$unknowns")
        }
    }

    /** Whether 4733 is showing; null when the list cannot be read. */
    private fun refusedCallNoticeUp(context: Context): Boolean? = runCatching {
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .any { it.id == RecordingNotificationHelper.BATTERY_EXEMPTION_NOTIFICATION_ID }
    }.getOrNull()

    /**
     * The app-start refusal's settle (§2.1 table): 15 s on an in-process main-looper Handler (gone with the process; a process
     * that dies first is re-checked by the first retry or the backup alarm), then the check runs on the worker.
     */
    fun scheduleSettleCheck(context: Context) {
        val app = context.applicationContext ?: context
        // One pending check per burst of refused starts (Kotlin LOW 4). An overdue mark (its Handler gone) does not block.
        val now = SystemClock.elapsedRealtime()
        if (now < settleDueAt + ForegroundStartGuard.SETTLE_MS) return
        settleDueAt = now + ForegroundStartGuard.SETTLE_MS
        runCatching {
            Handler(Looper.getMainLooper()).postDelayed(
                {
                    settleDueAt = Long.MIN_VALUE / 2
                    KeepAliveStartLog.worker { evaluateAndPost(app, Trigger.APP_START) }
                },
                ForegroundStartGuard.SETTLE_MS,
            )
        }.onFailure {
            settleDueAt = Long.MIN_VALUE / 2
            log(app, "keepalive-down notice: could not schedule the settle check (${it.javaClass.simpleName})")
        }
    }

    /** When the pending settle check is due (elapsed time); far in the past when none is pending. */
    @Volatile private var settleDueAt: Long = Long.MIN_VALUE / 2

    fun forgetForTest() { settleDueAt = Long.MIN_VALUE / 2 }

    /** A `cancel(id)`, never a state flag: a missed clear is healed by the next start. */
    fun clear(context: Context) = SilentFailureNotifier.clearKeepAliveDown(context)

    /** Queues one always-on line on the worker (callers on main use this). */
    @LegacyAlwaysOnLine
    fun logAsync(context: Context, line: String) {
        val app = context.applicationContext ?: context
        KeepAliveStartLog.worker { log(app, line) }
    }

    @LegacyAlwaysOnLine
    private fun log(context: Context, line: String) {
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(context, line) }
    }
}
