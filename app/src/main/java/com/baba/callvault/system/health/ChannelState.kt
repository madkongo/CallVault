/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.NotificationManager
import android.content.Context
import com.baba.callvault.services.recording.RecordingNotificationHelper

/**
 * The one reader of the alert channels' state (W3-G12 §4.2, checklist Q17). The risk reason, the post-time check, the buzz gate and the
 * phone profile all use it, so "blocked" means the same thing everywhere. Blocking a channel is the user's own act: nothing here changes,
 * recreates or reroutes a channel; a missing channel is the only thing the caller may recreate.
 */
object ChannelState {

    /** The error and the health-warning channels, plus the group the recording channels sit in. */
    const val GROUP_ID = "recording_channel_group"

    /** What is read from the phone: importance per channel (null = no such channel) and whether the group is blocked. */
    data class Snapshot(
        val appNotificationsEnabled: Boolean,
        val errorImportance: Int?,
        val healthImportance: Int?,
        val serviceImportance: Int?,
        val groupBlocked: Boolean,
    )

    /** Does "call failure alerts are switched off" hold? [UNKNOWN] is a read that failed: never the same as [NOT_HOLDING]. */
    enum class AlertsOff { HOLDS, NOT_HOLDING, UNKNOWN }

    /** [failure] is what made the read unknown (its class goes to the always-on line); null when the read worked. */
    data class Reading(val alertsOff: AlertsOff, val snapshot: Snapshot?, val missing: List<AlertChannel>, val failure: Exception? = null)

    /** The §4.2 table as a pure function of one [Snapshot]. */
    fun alertsOff(s: Snapshot): AlertsOff = when {
        !s.appNotificationsEnabled -> AlertsOff.NOT_HOLDING // NOTIFICATIONS_OFF holds instead: no double reason
        s.errorImportance == NotificationManager.IMPORTANCE_NONE || s.healthImportance == NotificationManager.IMPORTANCE_NONE -> AlertsOff.HOLDS
        s.groupBlocked -> AlertsOff.HOLDS
        else -> AlertsOff.NOT_HOLDING // silenced (LOW/MIN) is not blocked; a missing channel is recreated, not blamed on the user
    }

    /** The alert channels, as closed words for the always-on line. */
    enum class AlertChannel { ERROR, HEALTH }

    /** The channels of [s] that do not exist. */
    fun missing(s: Snapshot): List<AlertChannel> = buildList {
        if (s.errorImportance == null) add(AlertChannel.ERROR)
        if (s.healthImportance == null) add(AlertChannel.HEALTH)
    }

    /** Reads the phone; never throws. A failed read is [AlertsOff.UNKNOWN] with no snapshot. */
    fun read(context: Context): Reading = readerOverride?.invoke(context) ?: try {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return Reading(AlertsOff.UNKNOWN, null, emptyList(), IllegalStateException("no NotificationManager"))
        val snapshot = Snapshot(
            appNotificationsEnabled = manager.areNotificationsEnabled(),
            errorImportance = manager.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_ERROR)?.importance,
            healthImportance = manager.getNotificationChannel(SilentFailureNotifier.CHANNEL_ID)?.importance,
            serviceImportance = manager.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_SERVICE)?.importance,
            groupBlocked = manager.getNotificationChannelGroup(GROUP_ID)?.isBlocked == true,
        )
        Reading(alertsOff(snapshot), snapshot, missing(snapshot))
    } catch (e: Exception) {
        Reading(AlertsOff.UNKNOWN, null, emptyList(), e)
    }

    /** Test seam: the phone's channels. Null in production. */
    @Volatile internal var readerOverride: ((Context) -> Reading)? = null
}
