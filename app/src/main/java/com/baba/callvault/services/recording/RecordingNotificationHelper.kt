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
import android.media.AudioAttributes
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.format.DateUtils
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import com.baba.callvault.MainActivity
import com.baba.callvault.R
import com.baba.callvault.ui.navigation.NotificationDestination
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.health.ChannelState
import com.baba.callvault.system.health.RecordingRiskNotice
import com.baba.callvault.ProcessScope
import kotlinx.coroutines.launch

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

        /**
         * #564: the "Saving…" notice after a call, on its own channel so a person can switch it off in Android's settings and keep
         * "Recording service" on: the recording-start buzz obeys that channel ([BuzzGate.channelOf]). A blocked one only hides the notice;
         * the service stays in the foreground until the file is written. Created with the others, before any foreground post uses it.
         */
        const val CHANNEL_ID_SAVING = "recording_channel_saving"

        const val SERVICE_NOTIFICATION_ID = 1
        const val ERROR_NOTIFICATION_ID = 2
        const val BATTERY_EXEMPTION_NOTIFICATION_ID = 4733

        /** The tag of a route's folded notice on [ERROR_NOTIFICATION_ID]. */
        fun foldedTagOf(route: NoticeRoute): String = if (route == NoticeRoute.PHONE) "call:phone" else "call:app"

        /** An error notice expires after a day so a stale one never lingers (R29). */
        const val ERROR_TIMEOUT_MS = 24L * 60 * 60 * 1000

        /** A non-critical notice posted again within this long of the same one stays quiet (R29). */
        const val QUIET_REPEAT_MS = 2L * 60 * 1000

        private val lastPosted = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /** Test hook: a fixed clock for the quiet-repeat window. */
        internal var clockForTest: (() -> Long)? = null

        internal fun resetErrorHistoryForTest() {
            lastPosted.clear()
            blockedAnnounced.set(false)
            lastBuzzFailure.set(null)
        }

        /** The risk notice was asked once for the blocked alert channel; cleared when a post finds it open again. */
        private val blockedAnnounced = java.util.concurrent.atomic.AtomicBoolean(false)

        /** The class of the last buzz-state read failure told, so the line is written once per change. */
        private val lastBuzzFailure = java.util.concurrent.atomic.AtomicReference<Class<*>?>(null)

        /** The buzz is skipped for these reasons because the phone itself would not alert: the line says the notice was silent. */
        private val OS_QUIET = setOf(BuzzGate.Skip.CHANNEL_QUIET, BuzzGate.Skip.GROUP_BLOCKED, BuzzGate.Skip.DO_NOT_DISTURB)

        private const val SWIPE_REQUEST_BASE = 7100

        /** The two-pulse buzz of an error notice. */
        private val ERROR_VIBRATION: VibrationEffect
            get() = VibrationEffect.createWaveform(longArrayOf(0, 100, 800), intArrayOf(0, 46, 184), -1)

        private val channelsEnsured = EnsureOnce()

        /** The quiet-channel fallback line, once per standby (G03-B r2 LOW). */
        private val quietLineOnce = QuietStandbyChannel.LineOnce()

        /**
         * Buttons that end or change a recording ask for the phone to be unlocked (R32, every API: [LockScreenActions]), so nobody holding a
         * locked phone can stop it. Record and Mark are left as they were: starting a recording must stay one tap.
         */
        internal fun requiresUnlock(intentAction: String): Boolean = LockScreenActions.requiresUnlock(intentAction)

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

        val savingChannel = NotificationChannel(
            CHANNEL_ID_SAVING, context.getString(R.string.recording_channel_saving_name), NotificationManager.IMPORTANCE_LOW
        ).apply {
            this.group = groupId
            setSound(null, null)
            enableLights(false)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(savingChannel)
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

    fun getNotification(state: RecordingServiceState, simLabel: String? = null): Notification {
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
                titleRes = R.string.recording_notification_title
                contentRes = R.string.recording_started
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
                contentRes = R.string.recording_notification_not_recording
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
            .setContentTitle(
                if (!simLabel.isNullOrBlank() &&
                    (state is RecordingServiceState.Starting ||
                        (state is RecordingServiceState.Active && !state.isPaused))
                ) {
                    context.getString(R.string.recording_notification_title_sim, simLabel)
                } else {
                    context.getString(titleRes)
                }
            )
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
            builder.addAction(
                LockScreenActions.notificationAction(
                    context, notifAction.icon, notifAction.text, notifAction.intentAction,
                    RecordingForegroundService::class.java, Build.VERSION.SDK_INT,
                )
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
        NotificationCompat.Builder(context, CHANNEL_ID_SAVING)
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
        vibrate(ERROR_VIBRATION, BuzzKind.ERROR)
    }

    /**
     * Posts an error notice (R29, G12-C #374). [res] is the text; its [NoticeCause] gives the severity, so no notice is posted without one.
     *
     * A notice about a call ([NoticeRoute.PHONE] or [NoticeRoute.APP]) is folded per route (W3-G12 §4.1): the first one of a problem alerts
     * and stays until swiped, repeats of the same problem on later calls update it quietly, a worse problem or a swipe alerts again, and
     * a call alerts at most once on the error channel. A notice about no call ([NoticeRoute.NONE]) keeps today's own slot and quiet-repeat
     * rule. The text is the cause's own words and the call's time, never an exception message.
     */
    fun showErrorNotice(@StringRes asked: Int, route: NoticeRoute) {
        // BabApps #554 (b): "open CallVault" is no help off Wi-Fi or on a refused Wi-Fi; the text follows the readiness cause.
        val res = if (asked != R.string.recording_error_start_failed) asked else runCatching {
            ReadinessWifiWords.startFailedText(ReadinessNoticeText.current(context, ready = false), refusalLatched = false)
        }.getOrDefault(asked)
        val known = NoticeCause.of(res)
        if (known == null) CallEndLog.decision(context, SafeLine.of(DecisionLines.NOTICE_UNMAPPED, Arg.code(route)))
        val cause = known ?: NoticeCause.NOT_IN_TABLE
        if (route == NoticeRoute.NONE) postPlain(cause, res) else postFolded(route, cause)
    }

    /** A notice about no call: its own slot per cause, today's quiet-repeat rule for the few that did not cost a recording. */
    private fun postPlain(cause: NoticeCause, res: Int) {
        val message = context.getString(res)
        val tag = "error:" + (if (cause == NoticeCause.NOT_IN_TABLE) "other:$res" else cause.name)
        val now = (clockForTest ?: System::currentTimeMillis)()
        val minor = cause.quietRepeat
        val last = lastPosted[tag]
        val repeat = minor && last != null && now - last in 0..QUIET_REPEAT_MS
        lastPosted[tag] = now
        val builder = errorBuilder(message)
        if (minor) {
            builder.setAutoCancel(true).setTimeoutAfter(ERROR_TIMEOUT_MS).setOnlyAlertOnce(true).setSilent(repeat)
        } else {
            builder.setAutoCancel(false).setOnlyAlertOnce(false)
        }
        context.getSystemService(NotificationManager::class.java).notify(tag, ERROR_NOTIFICATION_ID, builder.build())
        if (repeat) {
            AppLogger.d("CV:ErrorNotice", "Non-critical error notice posted again without sound (within the quiet window)")
        } else {
            vibrate(ERROR_VIBRATION, BuzzKind.ERROR)
        }
    }

    /**
     * A notice that is not about a call on the error channel (R5-L2: the text file that kept deleted words, said while the screen may be
     * off, where a toast is missed). One slot per [tag]; it clears on a tap. Without notification permission it falls back to the toast the
     * user would have had. Never throws.
     */
    fun showTextNotice(@StringRes titleRes: Int, @StringRes textRes: Int, tag: String) {
        runCatching {
            if (!com.baba.callvault.system.permissions.PermissionChecks.hasNotificationPermission(context)) {
                com.baba.callvault.data.UserWrites.tell(context, textRes)
                return
            }
            ensureChannels(context)
            val message = context.getString(textRes)
            val builder = errorBuilder(message).setContentTitle(context.getString(titleRes)).setAutoCancel(true).setOnlyAlertOnce(true)
            context.getSystemService(NotificationManager::class.java).notify(tag, ERROR_NOTIFICATION_ID, builder.build())
        }.onFailure { CallEndLog.record(context, SafeLine.of(DecisionLines.TEXT_NOTICE_FAILED, Arg.cls(it))) }
    }

    /**
     * The notice that a recording has a gap (G02-D2, #400, r3 H3), made once at the end of the call: title [R.string.g02d2_gap_title], text
     * [R.string.g02d2_gap_text] (or [R.string.g02d2_gap_unchecked_text] when the audio after the gap was never checked). Silent. One slot, so a second one
     * replaces it. True when it was posted; false without notification permission or when the post failed (the caller says so in the always-on log).
     * Never throws.
     */
    fun showGapNotice(seconds: Int, unchecked: Boolean): Boolean = runCatching {
        if (!com.baba.callvault.system.permissions.PermissionChecks.hasNotificationPermission(context)) return@runCatching false
        ensureChannels(context)
        val message = context.getString(if (unchecked) R.string.g02d2_gap_unchecked_text else R.string.g02d2_gap_text, seconds)
        val builder = errorBuilder(message).setContentTitle(context.getString(R.string.g02d2_gap_title)).setAutoCancel(true).setOnlyAlertOnce(true).setSilent(true)
        context.getSystemService(NotificationManager::class.java).notify("takeover-gap", ERROR_NOTIFICATION_ID, builder.build())
        true
    }.getOrDefault(false)

    private fun errorBuilder(message: String): NotificationCompat.Builder {
        val open = PendingIntent.getActivity(
            context, NotificationDestination.Status.requestCode,
            Intent(context, MainActivity::class.java).apply {
                setPackage(context.packageName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(NotificationDestination.EXTRA, NotificationDestination.Status.key)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ID_ERROR)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.recording_error_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(open)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
    }

    /** A notice about a call: decided by [ErrorNoticeRuns], one alert per call, never on a blocked or silenced channel's buzz. */
    private fun postFolded(route: NoticeRoute, cause: NoticeCause) {
        val now = (clockForTest ?: System::currentTimeMillis)()
        val channels = ChannelState.read(context)
        val blocked = channels.alertsOff == ChannelState.AlertsOff.HOLDS
        if (!blocked) blockedAnnounced.set(false)
        channels.missing.takeIf { it.isNotEmpty() }?.let { missing ->
            ensureChannels(context, force = true)
            missing.forEach { CallEndLog.decision(context, SafeLine.of(DecisionLines.NOTICE_CHANNEL_MISSING, Arg.code(it))) }
        }
        // One alert per call, both ways (review L3): a call that already alerted on this channel posts this one silently. The budget is
        // read first and the fold decides with it, so a silenced post is stored as silent; the call's alert is taken after the notify.
        val posted = ErrorNoticeRuns.post(context, route, cause, CallKeys.current(route), now, budgetOpen = CallKeys.mayAlert(route))
        val decision = posted.decision
        val run = decision.next
        val loud = decision.loud
        val gate = if (loud && !blocked) BuzzGate.read(context, BuzzKind.ERROR, AppPreferences(context).isVibrationEnabled()) else null
        val why = when {
            gate is BuzzGate.Verdict.Quiet && gate.why in OS_QUIET -> if (gate.why == BuzzGate.Skip.DO_NOT_DISTURB) FoldWhy.DO_NOT_DISTURB else FoldWhy.CHANNEL_SILENCED
            else -> decision.why
        }
        val osQuiet = why == FoldWhy.DO_NOT_DISTURB || why == FoldWhy.CHANNEL_SILENCED

        val builder = errorBuilder(foldedText(run, decision, now))
        val shown = run.shown
        if (shown.quietRepeat) builder.setAutoCancel(true).setTimeoutAfter(ERROR_TIMEOUT_MS) else builder.setAutoCancel(false)
        if (loud) builder.setOnlyAlertOnce(false) else builder.setOnlyAlertOnce(true).setSilent(true)
        builder.setDeleteIntent(
            PendingIntent.getBroadcast(
                context, SWIPE_REQUEST_BASE + route.ordinal,
                Intent(context, NoticeSwipeReceiver::class.java).setPackage(context.packageName).putExtra(NoticeSwipeReceiver.EXTRA_ROUTE, route.name),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        try {
            context.getSystemService(NotificationManager::class.java).notify(foldedTagOf(route), ERROR_NOTIFICATION_ID, builder.build())
        } catch (t: Throwable) {
            // Not handed to the phone: the run must not say it was told (Q1).
            ErrorNoticeRuns.rollback(context, route, posted)
            throw t
        }
        if (loud) CallKeys.tryAlert(route) // the call's one alert is spent only now that the notice reached the phone

        val callAt = run.callKey.takeIf { it > 0 } ?: now
        val routeArg = Arg.code(route)
        val causeArg = Arg.code(cause)
        val whyArg = Arg.code(why)
        val runArg = Arg.count(run.count)
        // How long ago the call began, not its epoch: a number after a unit the redactor keeps (the epoch would need its own guard row).
        val callAtArg = Arg.ms((now - callAt).coerceAtLeast(0L))
        val line = when {
            blocked -> SafeLine.of(DecisionLines.NOTICE_NOT_SHOWN, routeArg, causeArg, whyArg, runArg, callAtArg)
            loud && !osQuiet -> SafeLine.of(DecisionLines.NOTICE_LOUD, routeArg, causeArg, whyArg, runArg, callAtArg)
            else -> SafeLine.of(DecisionLines.NOTICE_SILENT, routeArg, causeArg, whyArg, runArg, callAtArg)
        }
        CallEndLog.decision(context, line)
        if (blocked) announceBlockedChannels()
        if (gate == BuzzGate.Verdict.Buzz) buzz(ERROR_VIBRATION, BuzzKind.ERROR)
        if (gate is BuzzGate.Verdict.Unreadable) noteBuzzUnreadable(gate.failure)
    }

    private fun foldedText(run: RouteRun, decision: FoldDecision, now: Long): String {
        val callAt = run.callKey.takeIf { it > 0 } ?: now
        val lines = mutableListOf(context.getString(run.shown.res.takeIf { it != 0 } ?: R.string.recording_unexpected_error))
        if (run.also.isNotEmpty()) {
            lines += context.getString(R.string.notice_also, run.also.filter { it.res != 0 }.joinToString("; ") { context.getString(it.res) })
        }
        lines += context.getString(R.string.notice_call_at, DateUtils.formatDateTime(context, callAt, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH))
        if (decision.why == FoldWhy.SAME_CAUSE_QUIET) {
            lines += context.getString(
                R.string.notice_same_problem,
                DateUtils.formatDateTime(context, run.runSince, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH), run.count,
            )
        }
        return lines.joinToString("\n")
    }

    /** A blocked alert channel is found at a post: the alert-channel risk is announced at once (§4.2), once until it clears. */
    private fun announceBlockedChannels() {
        if (!blockedAnnounced.compareAndSet(false, true)) return
        ProcessScope.scope.launch {
            com.baba.callvault.utils.runCatchingSuspend { RecordingRiskNotice.evaluate(context, RecordingRiskNotice.Trigger.BOOT) }
        }
    }

    private fun noteBuzzUnreadable(failure: Exception) {
        if (lastBuzzFailure.getAndSet(failure.javaClass) == failure.javaClass) return
        CallEndLog.decision(context, SafeLine.of(DecisionLines.BUZZ_SKIPPED_UNREADABLE, Arg.cls(failure)))
    }


    /**
     * Triggers a vibration if enabled in settings, and only when the channel the notice belongs to would be heard: a silenced or blocked
     * channel, a blocked group, notifications off and Do Not Disturb all mean no buzz (W3-G12 §4.3). The usage tells the phone what the
     * buzz is for, so it is not dropped as a stray one (#394): an error is a notification, a state change a communication request.
     */
    fun vibrate(effect: VibrationEffect, kind: BuzzKind = BuzzKind.STATE_CHANGE) {
        val verdict = BuzzGate.read(context, kind, AppPreferences(context).isVibrationEnabled())
        if (verdict is BuzzGate.Verdict.Unreadable) {
            noteBuzzUnreadable(verdict.failure)
            return
        }
        if (verdict != BuzzGate.Verdict.Buzz) return
        buzz(effect, kind)
    }

    private fun buzz(effect: VibrationEffect, kind: BuzzKind) {
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        if (!vibrator.hasVibrator()) return
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(BuzzGate.vibrationUsage(kind)))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, AudioAttributes.Builder().setUsage(BuzzGate.audioUsage(kind)).build())
        }
    }
}
