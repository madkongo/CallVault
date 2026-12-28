/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * Under which id the phone-call service posts its notice (#692).
 *
 * Sharing the keep-alive's id ([SharedStatusNotice.ID]) relies on the keep-alive's "Ready" replacing the call's notice
 * at the end: Android does not cancel an id another foreground service still holds. When the user has blocked the
 * keep-alive's channel, Android drops every "Ready" post, so the call's notice stayed until it was swiped away (OPPO
 * CPH2689, ColorOS 16). Then the service posts under its own id: its own stopForeground removes the notice, and there
 * is no second notification beside it, because the keep-alive's is not shown.
 */
object StatusNoticeSharing {

    enum class Mode {
        /** Under [SharedStatusNotice.ID], in place of "Ready". */
        SHARED,

        /** Under the service's own id, because the keep-alive's channel is blocked. */
        OWN_ID,

        /** The VoIP recorder has this call; the service only stands aside, under its own id. */
        STAND_DOWN,
    }

    /**
     * Pure decision, made at each opening post. A start decides afresh, as before; any other post (a standby) only moves
     * to [Mode.OWN_ID] when the channel is blocked, and a stand-down instance stays one.
     */
    fun decide(isStartRequest: Boolean, voipCall: Boolean, keepAliveBlocked: Boolean, current: Mode): Mode = when {
        isStartRequest && voipCall -> Mode.STAND_DOWN
        isStartRequest -> if (keepAliveBlocked) Mode.OWN_ID else Mode.SHARED
        current == Mode.STAND_DOWN -> Mode.STAND_DOWN
        keepAliveBlocked -> Mode.OWN_ID
        else -> current
    }

    /** The mode for this opening post, read now; [log] gets one always-on line when it moves to [Mode.OWN_ID]. */
    fun next(context: Context, isStartRequest: Boolean, voipCall: Boolean, current: Mode, log: (SafeLine) -> Unit): Mode {
        val next = decide(isStartRequest, voipCall, keepAliveBlocked(context), current)
        if (next == Mode.OWN_ID && current != Mode.OWN_ID) log(SafeLine.of(CallLines.FGS_NOTICE_OWN_ID))
        return next
    }

    /**
     * The id the phone-call service posts [notification] under, with the claim made first. Claimed before posting, so the
     * keep-alive (on the same thread) never sees the id as free and re-posts "Ready" over it. A stand-down gives the id
     * back; a notice under its own id still marks the call as recorded, with nothing for the keep-alive to post.
     */
    fun claimId(mode: Mode, notification: Notification): Int = when (mode) {
        Mode.SHARED -> {
            SharedStatusNotice.claim(SharedStatusNotice.Owner.CARRIER, notification)
            SharedStatusNotice.ID
        }
        Mode.OWN_ID -> {
            SharedStatusNotice.holdOutsideId(SharedStatusNotice.Owner.CARRIER)
            RecordingNotificationHelper.SERVICE_NOTIFICATION_ID
        }
        Mode.STAND_DOWN -> {
            SharedStatusNotice.release(SharedStatusNotice.Owner.CARRIER)
            RecordingNotificationHelper.SERVICE_NOTIFICATION_ID
        }
    }

    /**
     * specialUse from Android 14 (its FGS type enforcement:
     * https://developer.android.com/about/versions/14/changes/fgs-types-required#special-use); Android 11-13 use the not yet
     * restricted dataSync (from Android 15 dataSync is limited to 6 hours in a time window).
     */
    fun foregroundType(sdk: Int): Int =
        if (sdk >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

    /** The always-on line for a call notice taken down by the service's own stop: under its own id it is gone (#692). */
    fun removedLine(mode: Mode): SafeLine = SafeLine.of(CallLines.FGS_CALL_NOTICE_REMOVED, Arg.flag(mode != Mode.SHARED))

    /** Whether the user switched the keep-alive's channel off. A missing channel or a failed read is "not blocked": today's sharing. */
    fun keepAliveBlocked(context: Context): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java)
            ?.getNotificationChannel(DaemonKeepAliveService.CHANNEL_ID)
            ?.importance == NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)
}
