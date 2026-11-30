/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.NotificationManager
import android.content.Context
import com.baba.callvault.system.health.ChannelState
import com.baba.callvault.utils.safelog.LogKeyed

/** Which notice a buzz belongs to: it decides the channel it must obey and the vibration usage. */
enum class BuzzKind { ERROR, STATE_CHANGE }

/**
 * Whether the hand-made buzz may run (W3-G12 §4.3, N2-089, #394). The channels keep `enableVibration(false)` (an existing channel's
 * vibration belongs to the user), so the buzz must obey what the user chose for the channel instead: a silenced or blocked channel,
 * a blocked group, app notifications off and Do Not Disturb all mean no buzz. A read that fails means no buzz for this notice (the
 * notice itself still posts).
 */
object BuzzGate {

    /** What the gate reads; [channelImportance] null is a channel that does not exist. */
    data class Inputs(
        val vibrationEnabled: Boolean,
        val appNotificationsEnabled: Boolean,
        val channelImportance: Int?,
        val groupBlocked: Boolean,
        val interruptionFilter: Int,
    )

    enum class Skip(override val logKey: String) : LogKeyed {
        SWITCH_OFF("switch-off"), NOTIFICATIONS_OFF("notifications-off"), CHANNEL_QUIET("channel-quiet"), GROUP_BLOCKED("group-blocked"), DO_NOT_DISTURB("dnd"),
    }

    sealed interface Verdict {
        data object Buzz : Verdict
        data class Quiet(val why: Skip) : Verdict
        /** The state could not be read: no buzz, and the reader's failure is said once. */
        data class Unreadable(val failure: Exception) : Verdict
    }

    /** The §4.3 table, in order. */
    fun decide(i: Inputs): Verdict = when {
        !i.vibrationEnabled -> Verdict.Quiet(Skip.SWITCH_OFF)
        !i.appNotificationsEnabled -> Verdict.Quiet(Skip.NOTIFICATIONS_OFF)
        i.channelImportance == null || i.channelImportance < NotificationManager.IMPORTANCE_DEFAULT -> Verdict.Quiet(Skip.CHANNEL_QUIET)
        i.groupBlocked -> Verdict.Quiet(Skip.GROUP_BLOCKED)
        i.interruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL -> Verdict.Quiet(Skip.DO_NOT_DISTURB)
        else -> Verdict.Buzz
    }

    /** The channel a [kind] of buzz must obey. */
    fun channelOf(kind: BuzzKind): String = when (kind) {
        BuzzKind.ERROR -> RecordingNotificationHelper.CHANNEL_ID_ERROR
        BuzzKind.STATE_CHANGE -> RecordingNotificationHelper.CHANNEL_ID_SERVICE
    }

    /** Reads the phone for [kind]; never throws. The in-app switch is [vibrationEnabled]. */
    fun read(context: Context, kind: BuzzKind, vibrationEnabled: Boolean): Verdict {
        readerOverride?.let { return it(kind, vibrationEnabled) }
        if (!vibrationEnabled) return Verdict.Quiet(Skip.SWITCH_OFF)
        return try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return Verdict.Unreadable(IllegalStateException("no NotificationManager"))
            decide(
                Inputs(
                    vibrationEnabled = true,
                    appNotificationsEnabled = manager.areNotificationsEnabled(),
                    channelImportance = manager.getNotificationChannel(channelOf(kind))?.importance,
                    groupBlocked = manager.getNotificationChannelGroup(ChannelState.GROUP_ID)?.isBlocked == true,
                    interruptionFilter = manager.currentInterruptionFilter,
                ),
            )
        } catch (e: Exception) {
            Verdict.Unreadable(e)
        }
    }

    /** The vibration usage of a buzz on API 33+ (`VibrationAttributes`): an error is a notification, a state change a communication request. */
    fun vibrationUsage(kind: BuzzKind): Int = when (kind) {
        BuzzKind.ERROR -> android.os.VibrationAttributes.USAGE_NOTIFICATION
        BuzzKind.STATE_CHANGE -> android.os.VibrationAttributes.USAGE_COMMUNICATION_REQUEST
    }

    /** The same usage for phones below API 33, which take `AudioAttributes`. */
    fun audioUsage(kind: BuzzKind): Int = when (kind) {
        BuzzKind.ERROR -> android.media.AudioAttributes.USAGE_NOTIFICATION
        BuzzKind.STATE_CHANGE -> android.media.AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST
    }

    /** Test seam: the verdict for a kind. Null in production. */
    @Volatile internal var readerOverride: ((BuzzKind, Boolean) -> Verdict)? = null
}
