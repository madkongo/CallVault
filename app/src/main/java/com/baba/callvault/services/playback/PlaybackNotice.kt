/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.session.MediaSession
import com.baba.callvault.MainActivity
import com.baba.callvault.R
import com.baba.callvault.ui.navigation.OpenRecordingRequest

/**
 * The playback notice of GitHub #96 (BabApps #536): ids, the channel, the intents and the builder. It uses the platform
 * [Notification.MediaStyle] with a [MediaSession] token (androidx.media is not a dependency).
 *
 * Every string comes from the context it is given, and the service always gives it [com.baba.callvault.system.LocalizedContext]'s,
 * so the notice follows the app's language (review L4).
 */
object PlaybackNotice {

    /** Notification id. 4720 is the keep-alive's and is never touched; [NotificationIdsTest] keeps every id unique. */
    const val ID = 4755
    const val CHANNEL_ID = "playback"

    const val RC_OPEN = 47550
    const val RC_PLAY = 47551
    const val RC_PAUSE = 47552
    const val RC_STOP = 47553
    const val RC_DELETE = 47554

    const val ACTION_PLAY = "com.baba.callvault.playback.action.PLAY"
    const val ACTION_PAUSE = "com.baba.callvault.playback.action.PAUSE"
    const val ACTION_STOP = "com.baba.callvault.playback.action.STOP"

    /** The session's custom Stop action: on Android 13+ the media controls draw it in slot 2 (the notification's own actions are ignored there). */
    const val CUSTOM_STOP = "com.baba.callvault.playback.STOP"

    private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    /** The one intent behind both the notification body and the session activity: it opens that recording, never destroys the activity ([Intent.FLAG_ACTIVITY_SINGLE_TOP], not CLEAR_TOP). */
    fun openIntent(context: Context, recordingName: String?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (!recordingName.isNullOrBlank()) intent.putExtra(OpenRecordingRequest.EXTRA, recordingName)
        return PendingIntent.getActivity(context, RC_OPEN, intent, FLAGS)
    }

    private fun broadcast(context: Context, code: Int, action: String): PendingIntent =
        PendingIntent.getBroadcast(context, code, Intent(context, PlaybackActionReceiver::class.java).setAction(action), FLAGS)

    fun ensureChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL_ID, context.getString(R.string.playback_notice_channel), NotificationManager.IMPORTANCE_LOW)
            .apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /** What one notice shows. [context] must already be the localized one. */
    data class View(
        val content: PlaybackNoticeContent.Content,
        val label: String?,
        val recordingName: String?,
        /** True while the service is in the foreground (playing). A paused notice is posted not ongoing, so it can be swiped (M2). */
        val ongoing: Boolean,
    )

    fun titleOf(context: Context, content: PlaybackNoticeContent.Content, label: String?): String =
        if (content.title == PlaybackNoticeContent.Title.LABEL && label != null) label else context.getString(R.string.playback_notice_title_private)

    fun stateTextOf(context: Context, content: PlaybackNoticeContent.Content): String = context.getString(
        when (content.stateLine) {
            PlaybackNoticeContent.StateLine.WAITS_FOR_CALL -> R.string.playback_waits_for_call
            PlaybackNoticeContent.StateLine.PLAYING -> R.string.playback_notice_state_playing
            PlaybackNoticeContent.StateLine.PAUSED -> R.string.playback_notice_state_paused
        },
    )

    /** The notice. Android 11-12 draw its [Notification.Action]s; 13+ draws the session's controls instead. */
    fun build(context: Context, token: MediaSession.Token?, view: View): Notification {
        val title = titleOf(context, view.content, view.label)
        val generic = context.getString(R.string.playback_notice_title_private)
        val publicVersion = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(generic)
            .build()
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(title)
            .setContentText(stateTextOf(context, view.content))
            .setContentIntent(openIntent(context, view.recordingName))
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setOngoing(view.ongoing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        // Swiping a paused notice stops playback and removes it; a playing one cannot be swiped on any version.
        if (!view.ongoing) builder.setDeleteIntent(broadcast(context, RC_DELETE, ACTION_STOP))
        val stop = Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_stop), context.getString(R.string.home_player_stop), broadcast(context, RC_STOP, ACTION_STOP)).build()
        // Play and Pause first when they are offered, Stop always; the compact view shows them all (at most two).
        val first = when {
            view.content.offersPlay -> Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_play), context.getString(R.string.home_player_play), broadcast(context, RC_PLAY, ACTION_PLAY)).build()
            view.content.stateLine == PlaybackNoticeContent.StateLine.PLAYING -> Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_pause), context.getString(R.string.home_player_pause), broadcast(context, RC_PAUSE, ACTION_PAUSE)).build()
            else -> null // paused with no Play to offer (app lock outside the app, or a call): Stop only
        }
        first?.let { builder.addAction(it) }
        builder.addAction(stop)
        val compact = if (first != null) intArrayOf(0, 1) else intArrayOf(0)
        val style = Notification.MediaStyle().setShowActionsInCompactView(*compact)
        if (token != null) style.setMediaSession(token)
        builder.setStyle(style)
        return builder.build()
    }

    /** The smallest legal notice, for the case that [build] itself threw: [android.app.Service.startForeground] still needs one. */
    fun fallback(context: Context): Notification =
        Notification.Builder(context, CHANNEL_ID).setSmallIcon(R.drawable.ic_play).build()
}
