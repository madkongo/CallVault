/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.baba.callvault.MainActivity
import com.baba.callvault.R
import com.baba.callvault.ui.navigation.NotificationDestination
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine

/** One button on the ongoing recording notification. */
private data class NotificationAction(val icon: Int, val text: String, val intentAction: String)

class RecordingNotificationHelper(base: Context) {

    /** Text, toasts and notifications follow the app's language, not only the phone's (BabApps item 123). */
    private val context: Context = LocalizedContext.of(base)

    companion object {
        const val CHANNEL_ID_SERVICE = "recording_channel_service"
        const val CHANNEL_ID_ERROR = "recording_channel_error"

        /** #375: the standby of a call the user's rules skipped. IMPORTANCE_LOW, so no heads-up; still has Record. */
        const val CHANNEL_ID_QUIET = "recording_channel_quiet"

        const val SERVICE_NOTIFICATION_ID = 1
        const val ERROR_NOTIFICATION_ID = 2
        const val BATTERY_EXEMPTION_NOTIFICATION_ID = 4733

        /** An error notice expires after a day so a stale one never lingers (R29). */
        const val ERROR_TIMEOUT_MS = 24L * 60 * 60 * 1000

        /** A non-critical notice posted again within this long of the same one stays quiet (R29). */
        const val QUIET_REPEAT_MS = 2L * 60 * 1000

        private val lastPosted = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /** Test hook: a fixed clock for the quiet-repeat window. */
        internal var clockForTest: (() -> Long)? = null

        internal fun resetErrorHistoryForTest() = lastPosted.clear()

        private val channelsEnsured = EnsureOnce()

        /** The quiet-channel fallback line, once per standby (G03-B r2 LOW). */
        private val quietLineOnce = QuietStandbyChannel.LineOnce()

        /**
         * Buttons that end or change a recording ask for the phone to be unlocked (R32, API 31+), so nobody holding a
         * locked phone can stop it. Record and Mark are left as they were: starting a recording must stay one tap.
         */
        internal fun requiresUnlock(intentAction: String): Boolean =
            intentAction == RecordingForegroundService.ACTION_STOP_RECORDING ||
                intentAction == RecordingForegroundService.ACTION_PAUSE_RECORDING ||
                intentAction == RecordingForegroundService.ACTION_RESUME_RECORDING

        /**
         * Creates the recording and error channels if they are missing. Called at app start and before any notice
         * that uses them is posted (review N22): until then they were created only by the phone-call service, so a
         * phone that only records app calls never had them.
         *
         * Done once per process, since every Mark or Pause re-posts the app-call notice; [force] creates them again,
         * for a foreground post that found one missing (a user or the phone can delete a channel while the app runs).
         * A failed attempt is retried on the next call.
         */
        fun ensureChannels(context: Context, force: Boolean = false) {
            channelsEnsured.run(force) {
                runCatching { RecordingNotificationHelper(context).createNotificationChannels() }
                    .onFailure { com.baba.callvault.utils.AppLogger.e("CV:RecNotif", "Could not create the recording notification channels: ${it.javaClass.simpleName}: ${it.message}") }
                    .isSuccess
            }
        }

        @androidx.annotation.VisibleForTesting
        fun resetEnsuredForTest() = channelsEnsured.reset()

        /**
         * The two-pulse buzz every recording state change uses: started, paused, resumed, ended.
         *
         * One definition rather than the same four literals repeated, so "the recording changed
         * state" always feels the same — including on the VoIP path, which previously felt like
         * nothing at all.
         */
        private val STATE_CHANGE_VIBRATION: VibrationEffect
            get() = VibrationEffect.createWaveform(
                longArrayOf(0, 300, 150, 300),
                intArrayOf(0, 64, 0, 128),
                -1,
            )
    }

    /**
     * Creates the Android notification channel for recording notifications.
     */

    fun createNotificationChannels() {
        val manager = context.getSystemService(NotificationManager::class.java)

        val groupId = "recording_channel_group"
        val group = NotificationChannelGroup(groupId, context.getString(R.string.recording_channel_group_name))
        manager.createNotificationChannelGroup(group)

        val serviceChannel = NotificationChannel(
            CHANNEL_ID_SERVICE, context.getString(R.string.recording_channel_service_name), NotificationManager.IMPORTANCE_HIGH
        ).apply {
            this.group = groupId
            // Alert channel should be visible but we handle vibration manually
            setSound(null, null)
            enableLights(false)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(serviceChannel)

        val errorChannel = NotificationChannel(
            CHANNEL_ID_ERROR, context.getString(R.string.recording_channel_error_name), NotificationManager.IMPORTANCE_HIGH
        ).apply {
            this.group = groupId
            enableVibration(false) // We handle vibration manually
            setShowBadge(true)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(errorChannel)

        val quietChannel = NotificationChannel(
            CHANNEL_ID_QUIET, context.getString(R.string.recording_channel_quiet_name), NotificationManager.IMPORTANCE_LOW
        ).apply {
            this.group = groupId
            setSound(null, null)
            enableLights(false)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(quietChannel)
    }

    /**
     * The channel for a quiet standby (#375): the quiet one unless the user blocked it or it is missing, then the
     * recording channel, so the Record action survives (brief correction B5). The fallback is logged.
     */
    private fun recordQuietChoice(line: SafeLine) {
        com.baba.callvault.system.diagnostics.CallEndLog.record(context, line)
    }

    private fun quietStandbyChannel(key: Any?): String {
        val importance = runCatching {
            context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID_QUIET)?.importance
        }.getOrNull()
        val choice = QuietStandbyChannel.choose(importance)
        choice.line?.takeIf { quietLineOnce.shouldLog(key) }?.let(::recordQuietChoice)
        return choice.channelId
    }

    fun getNotification(state: RecordingServiceState): Notification {
        val titleRes: Int
        val contentRes: Int
        // A list, not one slot. The notification is the only control surface during a call — the
        // screen is against the user's ear — and it offered exactly one button while the service had
        // supported ACTION_STOP_RECORDING all along, unreachable.
        val actions = mutableListOf<NotificationAction>()
        // Show the cross-country tip only when the call is actually detected as cross-country.
        // (Previously it also showed when metadata was merely unknown/not-yet-enriched, which made
        // local calls briefly appear "cross-country" early in the call.)
        val subRes: Int = if (state.metadata?.isCrossCountry == true) R.string.recording_notification_cross_country_tip else R.string.recording_notification_current_country_tip

        when (state) {
            is RecordingServiceState.Starting -> {
                titleRes = R.string.recording_standby_notification_title
                contentRes = R.string.recording_notification_waiting
            }
            is RecordingServiceState.Active -> {
                if (state.isPaused) {
                    titleRes = R.string.recording_standby_notification_title
                    contentRes = R.string.recording_notification_press_to_resume
                    actions += NotificationAction(
                        R.drawable.ic_mic,
                        context.getString(R.string.general_resume),
                        RecordingForegroundService.ACTION_RESUME_RECORDING
                    )
                } else {
                    titleRes = R.string.recording_notification_title
                    // Pause only where it really stops the audio (review C44); elsewhere the text names no action.
                    if (state.engine.supportsPause) {
                        contentRes = R.string.recording_notification_press_to_pause
                        actions += NotificationAction(
                            R.drawable.ic_mic,
                            context.getString(R.string.general_pause),
                            RecordingForegroundService.ACTION_PAUSE_RECORDING
                        )
                    } else {
                        contentRes = R.string.recording_notification_recording
                    }
                }
                // Marking a moment sits between Pause and Stop. It is the action most likely to be
                // pressed mid-sentence, without looking, while the phone is against an ear.
                // The count lives on the BUTTON, not in a toast. The action is pressed with the
                // notification shade open, and a toast renders behind the shade — so the only
                // confirmation the user could get was one they could not see. Here the label itself
                // ticks up, right under the thumb that just pressed it.
                val marks = PendingFlags.count()
                actions += NotificationAction(
                    R.drawable.ic_mic,
                    if (marks > 0) context.getString(R.string.general_flag_count, marks)
                    else context.getString(R.string.general_flag),
                    RecordingForegroundService.ACTION_FLAG_MOMENT
                )
                // Always last. Ending the recording is the one action here that cannot be undone,
                // and it must never sit where Pause has always been — people would end calls with
                // the muscle memory they built for pausing them.
                actions += NotificationAction(
                    R.drawable.ic_stop,
                    context.getString(R.string.general_stop),
                    RecordingForegroundService.ACTION_STOP_RECORDING
                )
            }
            else -> {
                titleRes = R.string.recording_standby_notification_title
                contentRes = R.string.recording_notification_press_to_start
                actions += NotificationAction(
                    R.drawable.ic_mic,
                    context.getString(R.string.general_record),
                    RecordingForegroundService.ACTION_MANUAL_START
                )
            }
        }

        // The delete intent is triggered when the user dismisses the notification (Thanks Android 14+).
        val deletePendingIntent = PendingIntent.getService(
            context, 99,
            Intent(context, RecordingForegroundService::class.java).apply {
                action = RecordingForegroundService.ACTION_NOTIFICATION_DISMISSED
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val channelId = if (state is RecordingServiceState.Standby && state.quiet) quietStandbyChannel(state.metadata) else CHANNEL_ID_SERVICE
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_mic)
            .setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
            .setContentTitle(context.getString(titleRes))
            .setContentText(context.getString(contentRes))
            .setSubText(context.getString(subRes))
            .setOngoing(true) // Almost useless starting Android 14+ :)
            .setDeleteIntent(deletePendingIntent) // Android 14+ workaround :)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC) // Nothing sensible here, and we want to show it on lockscreen.
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(state is RecordingServiceState.Active || state is RecordingServiceState.Starting) // Don't do a screen-incursion if we are already recording.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        actions.forEach { notifAction ->
            // A request code derived from the action itself, NOT a shared constant. With
            // FLAG_UPDATE_CURRENT two actions on the same code are the same PendingIntent: the
            // second registration rewrites the first, and both buttons then fire whichever intent
            // won. Stop and Pause sharing a code would mean tapping Pause could end the recording.
            val actionPendingIntent = PendingIntent.getService(
                context, notifAction.intentAction.hashCode(),
                Intent(context, RecordingForegroundService::class.java).apply {
                    action = notifAction.intentAction
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                NotificationCompat.Action.Builder(notifAction.icon, notifAction.text, actionPendingIntent)
                    .setAuthenticationRequired(requiresUnlock(notifAction.intentAction))
                    .build()
            )
        }

        return builder.build()
    }

    /**
     * A benign, silent, action-free foreground notice for the single instant the carrier service
     * must satisfy Android's "post a notification the moment you start" rule before it stands down
     * for a VoIP call it will not record. It carries NO Record button and makes no sound, and the
     * service removes it in the same turn — so the VoIP recorder's own notifications are the only
     * ones left, instead of "Call in progress — Press to start recording" lingering all call (#54).
     */
    fun getStandingAsideNotification(): Notification =
        NotificationCompat.Builder(context, CHANNEL_ID_SERVICE)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.recording_standby_notification_title))
            .setContentText(context.getString(R.string.recording_notification_waiting))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    /**
     * The quiet foreground notice while a finished call's file is still being written (review C110): the service stays in the
     * foreground so the phone does not freeze or kill the process before the encoder has written its end. Silent, no actions.
     */
    fun getSavingNotification(): Notification =
        NotificationCompat.Builder(context, CHANNEL_ID_SERVICE)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.note_saving))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    /**
     * Confirms that a mark landed, with the running total.
     *
     * A toast rather than a change to the notification: the marks cannot be listed until the call
     * ends and the file has a name, and a button that appears to do nothing simply gets pressed
     * again — which is how a single moment becomes five marks.
     */
    fun showFlagToast(count: Int) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                context,
                context.getString(R.string.recording_flag_added, count),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * Handles showing toasts for state changes.  It determines a toast based on the old and new state.
     * @param oldState The previous state of the recording service.
     * @param newState The new state of the recording service.
     */
    fun handleStateChangeToasts(oldState: RecordingServiceState, newState: RecordingServiceState) {
        if (oldState == newState) return // Ignore duplicates

        when (newState) {
            is RecordingServiceState.Standby -> {
                if (newState.metadata == null) {
                    showRecordingEnded()
                } else if (oldState !is RecordingServiceState.Standby) {
                    val dirLabel = newState.metadata.direction.labelResId.let { context.getString(it) }
                    showToast(context.getString(R.string.recording_toast_standby, dirLabel))
                }
            }
            is RecordingServiceState.Active -> {
                val wasActive = oldState is RecordingServiceState.Active
                val wasPaused = wasActive && (oldState as RecordingServiceState.Active).isPaused

                if (newState.isPaused && (!wasActive || !wasPaused)) {
                    // Recording was paused
                    showToast(context.getString(R.string.recording_toast_paused))
                    vibrate(STATE_CHANGE_VIBRATION)
                } else if (!newState.isPaused && wasPaused) {
                    // Recording was resumed
                    showToast(context.getString(R.string.recording_toast_resumed))
                    vibrate(STATE_CHANGE_VIBRATION)
                } else if (!newState.isPaused && !wasActive) {
                    showRecordingStarted()
                }
            }
            else -> {}
        }
    }

    /**
     * Shows a short Toast message on the UI thread.
     */
    /**
     * Tells the user a recording began or finished: the toast they know, and the same vibration.
     *
     * Extracted so the **VoIP path can say it too** (the start half added 2026-11-09 at a user's
     * request; before that an app call announced only its end). It could not before — this feedback hung off
     * [RecordingServiceState] transitions, which only [RecordingForegroundService] drives, and
     * `VoipRecordingCoordinator` deliberately does not go through that service. So an app call
     * recorded successfully and told the user nothing at all.
     *
     * That is worse than a missing nicety. With no confirmation, a VoIP call that silently *failed*
     * looks exactly like one that silently succeeded, and the only way to find out is to go looking
     * for the recording later — which is the failure users report most bitterly.
     *
     * Both halves stay opt-out: [showToast] honours the toast preference and [vibrate] the vibration
     * one, so this adds no new way to be noisy.
     */
    fun showRecordingStarted() {
        showToast(context.getString(R.string.recording_started))
        vibrate(STATE_CHANGE_VIBRATION)
    }

    fun showRecordingEnded() {
        showToast(context.getString(R.string.recording_toast_ended))
        vibrate(STATE_CHANGE_VIBRATION)
    }

    fun showToast(message: String) {
        if (!AppPreferences(context).isShowToastsEnabled()) return

        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    /** N26: a call was not recorded because Android refused the start; one tap opens the battery setting. */
    fun showBatteryExemptionNotification() {
        val message = context.getString(R.string.recording_error_start_refused)
        val open = PendingIntent.getActivity(
            context, ERROR_NOTIFICATION_ID,
            com.baba.callvault.services.call.ForegroundStartGuard.bestBatteryIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ERROR)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.recording_error_start_refused_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(open)
            .addAction(0, context.getString(R.string.recording_error_start_refused_action), open)
            // The same keep-alive start as 4741's (G07 §2.1): a notification action is a foreground-start exemption.
            .addAction(0, context.getString(R.string.keepalive_down_action_restart), KeepAliveDownNotice.restartIntent(context))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(BATTERY_EXEMPTION_NOTIFICATION_ID, notification)
        vibrate(VibrationEffect.createWaveform(longArrayOf(0, 100, 800), intArrayOf(0, 46, 184), -1))
    }

    /**
     * True when this [message] is one of the few notices that may repeat quietly. Everything else, including any
     * text not listed here, is treated as "this call was NOT recorded (or stopped early)" and always alerts.
     */
    private fun mayRepeatQuietly(message: String): Boolean = listOf(
        R.string.recording_error_drive_copy_failed, // the file is safe on the phone
        R.string.wifi_call_far_unknown, // recorded, only unverified
        R.string.wifi_call_switch_failed, // recorded the usual way
    ).any { context.getString(it) == message }

    /**
     * Posts an error notice (R29).
     *
     * Each distinct message has its own slot (a tag on the shared id), so a minor error can never replace
     * "this call is NOT being recorded". Notices that say a call was not recorded always alert, stay until swiped,
     * and a tap only opens Home. The few non-critical ones clear on tap and after [ERROR_TIMEOUT_MS], and posted
     * again within [QUIET_REPEAT_MS] of the same notice they update in place without sound or vibration.
     *
     * @param message Human-readable error description to show in the notification body.
     */
    fun showErrorNotification(message: String) {
        val tag = errorTag(message)
        val now = (clockForTest ?: System::currentTimeMillis)()
        val minor = mayRepeatQuietly(message)
        val last = lastPosted[tag]
        val repeat = minor && last != null && now - last in 0..QUIET_REPEAT_MS
        lastPosted[tag] = now
        val open = PendingIntent.getActivity(
            context, NotificationDestination.Status.requestCode,
            Intent(context, MainActivity::class.java).apply {
                setPackage(context.packageName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(NotificationDestination.EXTRA, NotificationDestination.Status.key)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID_ERROR)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.recording_error_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(open)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
        if (minor) {
            builder.setAutoCancel(true).setTimeoutAfter(ERROR_TIMEOUT_MS).setOnlyAlertOnce(true).setSilent(repeat)
        } else {
            builder.setAutoCancel(false).setOnlyAlertOnce(false)
        }
        context.getSystemService(NotificationManager::class.java).notify(tag, ERROR_NOTIFICATION_ID, builder.build())
        if (repeat) {
            AppLogger.d("CV:ErrorNotice", "Non-critical error notice posted again without sound (within the quiet window)")
        } else {
            vibrate(VibrationEffect.createWaveform(longArrayOf(0, 100, 800), intArrayOf(0, 46, 184), -1))
        }
    }

    private fun errorTag(message: String): String = "error:" + message.hashCode()

    /**
     * Triggers a vibration if enabled in settings.
     */
    fun vibrate(effect: VibrationEffect) {
        if (!AppPreferences(context).isVibrationEnabled()) return

        if (Build.VERSION.SDK_INT >= 31) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            if (manager.defaultVibrator.hasVibrator()) {
                manager.defaultVibrator.vibrate(effect)
            }
        } else {
            @Suppress("DEPRECATION")
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (vibrator.hasVibrator()) {
                vibrator.vibrate(effect)
            }
        }
    }
}
