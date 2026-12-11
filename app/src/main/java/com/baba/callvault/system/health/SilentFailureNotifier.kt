/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.services.recording.ReadinessNoticeText
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.baba.callvault.MainActivity
import com.baba.callvault.ui.navigation.NotificationDestination
import com.baba.callvault.R
import com.baba.callvault.system.wirelessDebuggingRowPendingIntent
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.system.storage.CutOffRescuePolicy
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines

/**
 * Tells the user when CallVault has quietly stopped doing its job.
 *
 * Two failures share this, because from where the user stands they are one thing — "the app is not
 * working and nobody said so":
 *
 * - **The recorder could not be brought up after a reboot.** Almost always the off-Wi-Fi case: the
 *   ADB listener does not survive a reboot and cannot be re-armed until the phone associates with a
 *   Wi-Fi network once. Until this, the app tried, failed, wrote a line to the log, and let the user
 *   find out by missing a call.
 * - **Recordings have stopped reaching Drive.** The failure that costs the most and shows the least:
 *   sync dies, recording carries on, everything looks fine, and it surfaces when the phone is
 *   replaced and the cloud copy nobody checked turns out not to exist.
 *
 * Both notifications are **self-clearing**. Posting a warning that outlives its cause is its own bug:
 * it teaches the user that CallVault's warnings are noise, and the next real one gets swiped away
 * with the rest.
 *
 * A channel of its own, at DEFAULT importance, so it is separable from the recording notifications —
 * a user who mutes the "recording started" chatter must not thereby mute "nothing is being recorded".
 */
object SilentFailureNotifier {

    private const val TAG = "CV:SilentFailure"
    /** The loud health channel; also read by [ChannelState] (a blocked one is a risk, G12-C). */
    const val CHANNEL_ID = "health_warnings"

    /** Good news and information: quiet, so the loud channel above is kept for "nothing is being recorded" (review R31). */
    private const val INFO_CHANNEL_ID = "health_info"

    private const val ALERTS_PREFS = "cv_health_alerts"

    /** Distinct IDs: the two conditions are independent and either may be true alone. */
    internal const val ID_RECORDER_UNAVAILABLE = 4716
    private const val ID_SYNC_STALLED = 4717
    private const val ID_SHIZUKU_STOPPED = 4718
    private const val ID_PAIRING_LOST = 4719
    private const val ID_CUT_OFF_SAVED = 4723
    private const val ID_TURNED_OFF_FOR_ANDROID = 4724
    private const val ID_STOPPED_BY_USER = 4725
    private const val ID_RETENTION_WAITING_FOR_DRIVE = 4726
    private const val ID_DRIVE_BACKUP_BROKEN = 4727

    /** A call saved in full across an app restart: its own id, so it never replaces a real cut-off notice (4723). */
    private const val ID_CALL_SAVED_AFTER_RESTART = 4735

    /** R5: the one combined "Calls may not be recorded" notice. 4720 is the keep-alive's and is never touched. */
    private const val ID_RECORDING_AT_RISK = 4734

    /** Audit #10: "Wireless debugging was turned off. Was that you?" */
    private const val ID_WD_TURNED_OFF_ASK = 4736

    /** Another process holds the microphone, which the user can stop (stuck-mic heal, GitHub #92). */
    private const val ID_MIC_HELD_BY_OTHER = 4737

    /** BabApps #407: Android 17 QPR3 no longer lets the app write Wireless debugging; said once per build. */
    private const val ID_WD_WRITE_BLOCKED_INFO = 4738

    /** BabApps #407: Wireless debugging is off, nothing can switch it on, one tap opens its row. */
    private const val ID_WD_NEEDS_USER = 4739

    /** BabApps #418: Samsung Auto Blocker is turning USB and Wireless debugging off; one tap opens its screen. */
    private const val ID_AUTO_BLOCKER = 4740

    /** G07-A (N2-018): the keep-alive is down and Android will not start it by itself; see KeepAliveDownNotice. */
    internal const val ID_KEEPALIVE_DOWN = 4741

    /** G16-C (AIDL-SLOTS.md): "N calls were deleted from Drive" (one per marking pass, §4.4). */
    internal const val ID_DRIVE_MARKED_DELETED = 4746

    /** G16-C (AIDL-SLOTS.md): "Drive backup is waiting for unmetered Wi-Fi: N calls" (§4.1, L5). */
    internal const val ID_DRIVE_WAITING_WIFI = 4747

    /** G04-E (#124): a call was not recorded because "only during calls" needs a Wi-Fi network that allowed Wireless debugging. Not in AIDL-SLOTS.md yet: the coordinator records it. */
    internal const val ID_DURING_CALLS_NOT_RECORDED = 4751

    /** AIDL-SLOTS.md: 4743, the calls that started before the first unlock (G07-C's id, used here first). */
    internal const val ID_MISSED_BEFORE_UNLOCK = 4743

    /** G04-E2 (#496): "CallVault can't refresh its pairing; Android forgets it around <date>". Not in AIDL-SLOTS.md yet: the coordinator records it. */
    internal const val ID_PAIRING_REFRESH_FAILS = 4752

    /** G04-E2 round 2: the short listener could not be closed and the close pass gave up. Not in AIDL-SLOTS.md yet: the coordinator records it. */
    internal const val ID_PAIRING_LISTENER_STUCK = 4753

    /** Every id this object posts, for the uniqueness guard test (review C36). */
    internal val ALL_IDS = listOf(
        ID_RECORDER_UNAVAILABLE, ID_SYNC_STALLED, ID_SHIZUKU_STOPPED, ID_PAIRING_LOST, ID_CUT_OFF_SAVED,
        ID_TURNED_OFF_FOR_ANDROID, ID_STOPPED_BY_USER, ID_RETENTION_WAITING_FOR_DRIVE, ID_DRIVE_BACKUP_BROKEN,
        ID_RECORDING_AT_RISK, ID_CALL_SAVED_AFTER_RESTART, ID_WD_TURNED_OFF_ASK, ID_MIC_HELD_BY_OTHER,
        ID_WD_WRITE_BLOCKED_INFO, ID_WD_NEEDS_USER, ID_AUTO_BLOCKER, ID_KEEPALIVE_DOWN, ID_DRIVE_MARKED_DELETED, ID_DRIVE_WAITING_WIFI,
        ID_DURING_CALLS_NOT_RECORDED, ID_MISSED_BEFORE_UNLOCK, ID_PAIRING_REFRESH_FAILS, ID_PAIRING_LISTENER_STUCK,
    )

    /**
     * 4741 (design G07 §2.1, r2 M1): the keep-alive is down and a start just failed. The text states only the present, and is
     * chosen by the battery exemption read at post time ([exempt]): not exempt → the battery advice and Allow in background;
     * exempt → no advice and no Allow action (it is already on); unknown → no advice, the Allow action kept. [restart] is a
     * notification action (a foreground-start exemption). Quiet when posted again within a day. Returns whether it was shown.
     */
    fun warnKeepAliveDown(context: Context, exempt: Boolean?, restart: PendingIntent, allow: PendingIntent, killed: Boolean = false): Boolean {
        val loc = LocalizedContext.of(context)
        val actions = buildList {
            add(loc.getString(R.string.keepalive_down_action_restart) to restart)
            if (exempt != true) add(loc.getString(R.string.keepalive_down_action_allow) to allow)
        }
        return post(
            context,
            id = ID_KEEPALIVE_DOWN,
            quietRepeat = true,
            title = loc.getString(R.string.keepalive_down_title),
            // G07-D (§5.5): after repeated background kills by the phone, the same slot says so (the message for a fight, not a one-off).
            text = loc.getString(
                when {
                    killed -> R.string.keepalive_down_text_killed
                    exempt == false -> R.string.keepalive_down_text
                    else -> R.string.keepalive_down_text_exempt
                },
            ),
            extraActions = actions,
        )
    }

    /** Any keep-alive start, a user stop, or recording switched off: 4741 goes. */
    fun clearKeepAliveDown(context: Context) = clear(context, ID_KEEPALIVE_DOWN)

    /**
     * A recorder-down alert from the boot path, the start-up window's end or Shizuku's lifecycle (design W3-G07 §3.1, N2-072): the cause is the one diagnosis
     * ([ReadinessNoticeText.current], with [hint], newer than any cached read), the words the R1 alert's own ([ReadinessNoticeText.downTextNow]); the start-up window
     * holds start-up causes (BabApps #538); recording switched off posts nothing (C61). One always-on line per call. Off the main thread. True when shown.
     */
    fun warnRecorderDownNow(
        context: Context,
        source: com.baba.callvault.services.recording.DownSource,
        hint: com.baba.callvault.services.recording.CauseHint? = null,
    ): Boolean {
        val notice = runCatching { ReadinessNoticeText.current(context, ready = false, hint = hint) }.getOrNull()
        val cause: Arg = notice?.let { Arg.code(it) } ?: Arg.line(SafeLine.of(SystemLines.WORD_UNREADABLE))
        if (AppPreferences(context).getRecordingState() == com.baba.callvault.data.RecordingState.STOPPED) {
            downLine(context, SafeLine.of(SystemLines.ALERT_SHOWN_OFF, Arg.code(source), cause))
            return false
        }
        // G04-E (#124, design §7.4): between calls a down recorder is normal in "only during calls", so there is no alert for it.
        if (notice in com.baba.callvault.services.recording.ReadinessNotice.DURING_CALLS_IDLE) {
            downLine(context, SafeLine.of(SystemLines.ALERT_NOT_NEEDED_DURING_CALLS))
            return false
        }
        val gate = com.baba.callvault.services.boot.StartupNotices.downGate(context, source, notice) // BabApps #538: the start-up window may hold this post
        com.baba.callvault.services.boot.StartupNotices.beforeDownPost(context, gate, notice)?.let { return it }
        val loc = LocalizedContext.of(context)
        val shown = post(
            context,
            id = ID_RECORDER_UNAVAILABLE,
            title = loc.getString(R.string.notif_health_down_title),
            text = loc.getString(ReadinessNoticeText.downTextNow(context, notice)),
        )
        downLine(context, SafeLine.of(SystemLines.ALERT_SHOWN, Arg.code(source), cause, Arg.flag(shown)))
        com.baba.callvault.services.boot.StartupNotices.closeAfterPost(context, gate, shown)
        com.baba.callvault.services.recording.RecorderDownState.alerted = true // Home never reads Ready under this alert (G07-B §3.3)
        // A late binder may have connected (and cleared) while the cause was read off main: then this alert is false (G07-B r2 L1).
        if (com.baba.callvault.server.RecorderConnection.isConnected) {
            clearRecorderUnavailable(context)
            downLine(context, SafeLine.of(SystemLines.ALERT_CLEARED, Arg.code(source)))
            return false
        }
        return shown
    }

    private fun downLine(context: Context, line: SafeLine) {
        AppLogger.i(TAG, line.render())
        runCatching { com.baba.callvault.integrations.adb.UsbDebuggingEvents.record(context, line) }
    }

    /**
     * The recorder has stayed down past the grace period (review R1; see
     * [com.baba.callvault.services.recording.RecorderDownAlertPolicy]). Same id as [warnRecorderDownNow], so it
     * replaces the boot/Shizuku warning instead of stacking, and the ready-clear that already exists takes it down.
     * [reason] is the localized sentence for the cause. Returns whether it was actually shown.
     */
    fun warnRecorderDown(context: Context, reason: String): Boolean = post(
        context,
        id = ID_RECORDER_UNAVAILABLE,
        title = LocalizedContext.of(context).getString(R.string.notif_health_down_title),
        text = reason,
    )

    /**
     * Android forgot CallVault's Wireless-debugging pairing (issue #43).
     *
     * Posted once, when [com.baba.callvault.integrations.adb.PairingLoss] first decides the pairing is gone,
     * because the user may not open the app for days — the reporter found out only when calls stopped
     * recording. The tap opens Home, whose status card runs the pairing flow.
     */
    fun warnPairingLost(context: Context) = post(
        context,
        id = ID_PAIRING_LOST,
        title = LocalizedContext.of(context).getString(R.string.home_status_pairing_lost_title),
        // Not Home's card text: that one says "tap here", and here a tap opens Home, not the pairing flow.
        text = LocalizedContext.of(context).getString(R.string.notif_readiness_pairing_lost_text),
    )

    /**
     * A call was cut off because the phone closed CallVault, and what had been recorded was saved (backlog #5).
     *
     * Before this, such a call simply had no recording and nothing said why — a tester found out only by
     * looking for it. Says what happened, that the part up to the cut was kept, and which file it is.
     */
    fun noteCutOffRecordingSaved(
        context: Context,
        fileName: String,
        crashed: Boolean = false,
        savedMillis: Long = 0L,
    ) = post(
        context,
        id = ID_CUT_OFF_SAVED,
        info = true,
        title = LocalizedContext.of(context).getString(R.string.notif_cut_off_saved_title),
        // A crash is CallVault's own fault and says so, with how much was kept (BabApps item 104).
        text = if (crashed) {
            LocalizedContext.of(context).getString(
                R.string.notif_cut_off_crashed_text,
                if (savedMillis > 0L) CutOffRescuePolicy.savedLengthLabel(savedMillis) else "?",
                fileName,
            )
        } else {
            LocalizedContext.of(context).getString(R.string.notif_cut_off_saved_text, fileName)
        },
        // The file is named after the contact; the lock screen gets the title only (R32).
        publicText = LocalizedContext.of(context).getString(R.string.notif_cut_off_saved_text_public),
    )

    /** The app was killed mid-call but the recorder kept going and the whole call was saved (not a cut-off). */
    fun noteCallSavedAfterRestart(context: Context, fileName: String, ranOnSeconds: Int = 0) = post(
        context,
        id = ID_CALL_SAVED_AFTER_RESTART,
        info = true,
        title = LocalizedContext.of(context).getString(R.string.notif_call_saved_after_restart_title),
        text = if (ranOnSeconds > 0) LocalizedContext.of(context).getString(R.string.notif_call_saved_after_restart_ran_on_text, fileName, ranOnSeconds)
        else LocalizedContext.of(context).getString(R.string.notif_call_saved_after_restart_text, fileName),
        publicText = LocalizedContext.of(context).getString(R.string.notif_cut_off_saved_text_public),
    )

    /**
     * Settings this phone's Android version can never honour were switched off (backlog #1).
     *
     * Posted once: the switches are off afterwards, so the next start finds nothing to turn off. Said out
     * loud because an existing user chose these, and a setting that quietly flips itself off reads as a bug.
     */
    fun noteTurnedOffForAndroidVersion(context: Context, settingLabels: List<String>) = post(
        context,
        id = ID_TURNED_OFF_FOR_ANDROID,
        info = true,
        title = LocalizedContext.of(context).getString(R.string.notif_turned_off_for_android_title),
        text = LocalizedContext.of(context).getString(
            R.string.notif_turned_off_for_android_text,
            settingLabels.joinToString(", "),
            android.os.Build.VERSION.RELEASE.orEmpty(),
        ),
    )

    /**
     * The user stopped CallVault (Active apps -> Stop, or Force stop), and it hears no calls until opened again.
     * Posted at the next start, once per stop (BabApps item 115).
     */
    /**
     * Wireless debugging went off with a real Wi-Fi change nearby but the user could have been tapping (audit #10). Quiet.
     * It stays the user's until they say otherwise: only "No, turn it back on" (the user-request receiver) lets CallVault
     * switch it on again; "Yes, keep it off" just dismisses.
     */
    fun askWirelessDebuggingTurnedOff(context: Context, nobodyKnows: Boolean = false): Boolean {
        val l = LocalizedContext.of(context)
        return post(
            context,
            id = ID_WD_TURNED_OFF_ASK,
            info = true,
            title = l.getString(R.string.notif_wd_off_ask_title),
            // "Nobody knows" (BabApps #434): nothing proved who switched it off, so it is not claimed to be the user's.
            // Round 3 (L3): true NOW. With the recorder down, calls are not recorded until it is back on, not only "after the next restart".
            text = l.getString(
                when {
                    !nobodyKnows -> R.string.notif_wd_off_ask_text
                    !com.baba.callvault.server.RecorderConnection.isConnected -> R.string.notif_wd_off_ask_unknown_down_text
                    else -> R.string.notif_wd_off_ask_unknown_text
                },
            ),
            extraActions = listOf(
                l.getString(R.string.notif_wd_off_ask_yes) to
                    com.baba.callvault.services.recording.WirelessDebuggingActionReceiver.keepOffPendingIntent(context),
                l.getString(R.string.notif_wd_off_ask_no) to
                    com.baba.callvault.services.recording.WirelessDebuggingActionReceiver.pendingIntent(context),
            ),
        )
    }

    /**
     * This build of Android refuses the app's own writes to the debugging switches (BabApps #407). Informational and quiet;
     * the caller says it once per build ([AdbWriteBlockNotice]).
     */
    fun noteWirelessDebuggingWriteBlocked(context: Context): Boolean {
        val l = LocalizedContext.of(context)
        return post(
            context,
            id = ID_WD_WRITE_BLOCKED_INFO,
            info = true,
            title = l.getString(R.string.notif_wd_blocked_info_title),
            text = l.getString(R.string.notif_wd_blocked_info_text),
            contentIntent = context.wirelessDebuggingRowPendingIntent(ID_WD_WRITE_BLOCKED_INFO),
        )
    }

    /**
     * "Only during calls" could not arm for this call (BabApps #124, design W1-G04 §7.3): no Wi-Fi, or a network that never allowed Wireless
     * debugging. [needsNetworkAllowed] asks the user to tap "Always allow"; otherwise it says the mode needs Wi-Fi. Quiet when repeated.
     */
    fun noteDuringCallsNotRecorded(context: Context, needsNetworkAllowed: Boolean): Boolean {
        val l = LocalizedContext.of(context)
        val (title, text) =
            if (needsNetworkAllowed) R.string.g04e_notif_network_title to R.string.g04e_notif_network_text
            else R.string.g04e_notif_not_recorded_title to R.string.g04e_notif_not_recorded_text
        return post(
            context,
            id = ID_DURING_CALLS_NOT_RECORDED,
            title = l.getString(title),
            text = l.getString(text),
            quietRepeat = true,
            contentIntent = context.wirelessDebuggingRowPendingIntent(ID_DURING_CALLS_NOT_RECORDED),
        )
    }

    /**
     * N2-019: how many calls started between the restart and the first unlock without a recording; only a count, said once.
     * [capped] says the read stopped at its row cap, so the count is "at least": the text reads `n+` (the plural form still follows [count]).
     * Says [MissedNoticeResult.Shown] only when the notice can be seen; every other outcome names why, and the caller then marks nothing as told.
     */
    fun noteCallsMissedBeforeUnlock(
        context: Context,
        count: Int,
        capped: Boolean = false,
        /** The wall time of the restart these calls belong to when it is NOT the one that posts the notice: the text then names it, and it is posted beside a notice of the current restart. */
        earlierRestartWallMs: Long? = null,
        contentIntent: PendingIntent? = null,
        deleteIntent: PendingIntent? = null,
    ): MissedNoticeResult {
        val l = LocalizedContext.of(context)
        // "Shown" means a person can see it: notify() returns normally for a switched-off app or a blocked channel and shows nothing (N2-019 r2).
        val blocked = try {
            seenBlock(context)
        } catch (e: Exception) {
            return MissedNoticeResult.Failed(e)
        }
        if (blocked != null) return MissedNoticeResult.Blocked(blocked)
        var failure: Throwable? = null
        val shown = post(
            context,
            id = ID_MISSED_BEFORE_UNLOCK,
            info = true,
            title = l.getString(R.string.g04e_notif_missed_title),
            text = missedText(l, count, capped, earlierRestartWallMs),
            tag = earlierRestartWallMs?.let { "earlier_$it" },
            contentIntent = contentIntent,
            deleteIntent = deleteIntent,
            onFailure = { failure = it },
        )
        return if (shown) MissedNoticeResult.Shown else MissedNoticeResult.Failed(failure)
    }

    private fun missedText(l: Context, count: Int, capped: Boolean, earlierRestartWallMs: Long?): String {
        val shown = if (capped) "$count+" else count.toString()
        if (earlierRestartWallMs == null) return l.resources.getQuantityString(R.plurals.g07c_notif_missed_text, count, shown)
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, l.resources.configuration.locales[0])
            .format(java.util.Date(earlierRestartWallMs))
        return l.getString(R.string.g07c_notif_missed_earlier_text, shown, date)
    }

    /** Why a notice on the info channel cannot be seen right now, or null when it can: the permission, the app's notifications, the channel. */
    private fun seenBlock(context: Context): NoticeBlock? {
        if (!PermissionChecks.hasNotificationPermission(context)) return NoticeBlock.PERMISSION_DENIED
        createChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: throw IllegalStateException("no NotificationManager")
        if (!manager.areNotificationsEnabled()) return NoticeBlock.NOTIFICATIONS_OFF
        if (manager.getNotificationChannel(INFO_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return NoticeBlock.CHANNEL_OFF
        return null
    }

    /** What stops a notice from being seen: the user's own switches, named so the always-on line can say which. */
    enum class NoticeBlock { PERMISSION_DENIED, NOTIFICATIONS_OFF, CHANNEL_OFF }

    /** The outcome of [noteCallsMissedBeforeUnlock]: only [Shown] means the calls may be marked as told. */
    sealed interface MissedNoticeResult {
        data object Shown : MissedNoticeResult
        data class Blocked(val why: NoticeBlock) : MissedNoticeResult
        /** [cause] is what notify() threw, or null when the post returned false without one. */
        data class Failed(val cause: Throwable?) : MissedNoticeResult
    }

    /** Wireless debugging is off and nothing of ours can switch it on: the tap opens the row the user has to flip. */
    fun askToSwitchWirelessDebuggingOn(context: Context, kind: com.baba.callvault.integrations.adb.WdAsk): Boolean {
        val l = LocalizedContext.of(context)
        val (title, text) = when (kind) {
            com.baba.callvault.integrations.adb.WdAsk.SWITCH_ON -> R.string.notif_wd_needed_title to R.string.notif_wd_needed_text
            com.baba.callvault.integrations.adb.WdAsk.CHECK -> R.string.notif_wd_check_title to R.string.notif_wd_check_text
            com.baba.callvault.integrations.adb.WdAsk.CYCLE -> R.string.notif_wd_cycle_title to R.string.notif_wd_cycle_text
        }
        return post(
            context,
            id = ID_WD_NEEDS_USER,
            title = l.getString(title),
            text = l.getString(text),
            quietRepeat = true,
            contentIntent = context.wirelessDebuggingRowPendingIntent(ID_WD_NEEDS_USER),
        )
    }

    /**
     * Samsung Auto Blocker undoes every debugging switch we turn on (BabApps #418). The caller says it once per state
     * ([com.baba.callvault.integrations.adb.AutoBlockerNotice]); a repeat is quiet. [inferred] words it as what CallVault sees.
     * The tap and the button both open Samsung's Auto Blocker screen (or the Security settings).
     */
    fun warnAutoBlocker(context: Context, inferred: Boolean): Boolean {
        val l = LocalizedContext.of(context)
        return post(
            context,
            id = ID_AUTO_BLOCKER,
            title = l.getString(if (inferred) R.string.notif_autoblocker_maybe_title else R.string.notif_autoblocker_title),
            text = l.getString(if (inferred) R.string.notif_autoblocker_maybe_text else R.string.notif_autoblocker_text),
            actionLabel = l.getString(R.string.notif_autoblocker_action),
            quietRepeat = true,
            contentIntent = com.baba.callvault.system.AutoBlockerSettings.pendingIntent(context, ID_AUTO_BLOCKER),
        )
    }

    /**
     * The same notification (4740) BEFORE the block (design W1-G04 §2.3, #418): the shell reads Auto Blocker armed while the recorder still
     * lives, or set to turn itself back on. Same button to Auto Blocker; the text names "Turn on automatically".
     */
    fun warnAutoBlockerArmed(context: Context): Boolean {
        val l = LocalizedContext.of(context)
        return post(
            context,
            id = ID_AUTO_BLOCKER,
            title = l.getString(R.string.notif_autoblocker_armed_title),
            text = l.getString(R.string.notif_autoblocker_armed_text),
            actionLabel = l.getString(R.string.notif_autoblocker_action),
            quietRepeat = true,
            contentIntent = com.baba.callvault.system.AutoBlockerSettings.pendingIntent(context, ID_AUTO_BLOCKER),
        )
    }

    fun clearAutoBlocker(context: Context) = clear(context, ID_AUTO_BLOCKER)

    /** The request is answered: Wireless debugging is on again, or the recorder is back. */
    fun clearWirelessDebuggingSwitchOnRequest(context: Context) = clear(context, ID_WD_NEEDS_USER)

    /** Takes the question down (the user switched it on by hand, or answered). */
    fun clearWirelessDebuggingQuestion(context: Context) = clear(context, ID_WD_TURNED_OFF_ASK)

    fun noteStoppedByUser(context: Context) = post(
        context,
        id = ID_STOPPED_BY_USER,
        title = LocalizedContext.of(context).getString(R.string.notif_stopped_by_user_title),
        text = LocalizedContext.of(context).getString(R.string.notif_stopped_by_user_text),
    )

    /**
     * The Drive sweep gave up listing the Drive folder (review C11): nothing reaches Drive until it can.
     * [reason] is a few localized words. Posted and cleared through [com.baba.callvault.system.storage.DriveBackupNotice].
     * Returns whether it was actually shown.
     */
    fun warnDriveBackupBroken(context: Context, reason: String): Boolean = post(
        context,
        id = ID_DRIVE_BACKUP_BROKEN,
        title = LocalizedContext.of(context).getString(R.string.notif_drive_backup_title),
        text = LocalizedContext.of(context).getString(R.string.notif_drive_backup_text, reason),
    )

    /**
     * Something on the phone may stop calls being recorded (R5; see [RecordingRiskNotice]). One fixed id, so a
     * later post updates this notice in place. The tap and the [actionLabel] action both open Home.
     * Returns whether it was actually shown.
     */
    fun warnRecordingAtRisk(context: Context, title: String, text: String, actionLabel: String): Boolean = post(
        context,
        id = ID_RECORDING_AT_RISK,
        title = title,
        text = text,
        actionLabel = actionLabel,
    )

    /** Another process holds the microphone and CallVault cannot clear it; the one stuck-mic case the user must act on. */
    fun warnMicHeldByOther(context: Context): Boolean = post(
        context,
        id = ID_MIC_HELD_BY_OTHER,
        quietRepeat = true,
        title = LocalizedContext.of(context).getString(R.string.notif_mic_held_title),
        text = LocalizedContext.of(context).getString(R.string.notif_mic_held_text),
    )

    /** The microphone is free again, or the check found another cause. */
    fun clearMicHeldByOther(context: Context) = clear(context, ID_MIC_HELD_BY_OTHER)

    /** Whether the risk notice is on screen now; null when the list could not be read (a caller treats that as "not showing"). */
    fun recordingAtRiskShowing(context: Context): Boolean? =
        runCatching { context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == ID_RECORDING_AT_RISK } }.getOrNull()

    /** No reason holds any more. */
    fun clearRecordingAtRisk(context: Context) = clear(context, ID_RECORDING_AT_RISK)

    /** Drive was reached again. */
    fun clearDriveBackupBroken(context: Context) = clear(context, ID_DRIVE_BACKUP_BROKEN)

    /** G16 §4.1: [count] calls wait on the phone for unmetered Wi-Fi; one fixed id, updated in place, quiet when repeated. */
    fun warnDriveWaitingForWifi(context: Context, count: Int): Boolean {
        val localized = LocalizedContext.of(context)
        return post(
            context,
            id = ID_DRIVE_WAITING_WIFI,
            title = localized.getString(R.string.drive_waiting_wifi_title),
            text = localized.resources.getQuantityString(R.plurals.drive_waiting_wifi_notice, count, count),
            info = true,
            quietRepeat = true,
        )
    }

    fun clearDriveWaitingForWifi(context: Context) = clear(context, ID_DRIVE_WAITING_WIFI)

    /**
     * G16 §4.4: a presence pass marked [count] calls deleted in Drive (two listed GONEs a day apart), so they are not uploaded again;
     * they are still on this phone. An information notice; the caller posts it once per marking pass. Returns whether it was shown.
     */
    fun warnDriveCallsMarkedDeleted(context: Context, count: Int): Boolean {
        val localized = LocalizedContext.of(context)
        return post(
            context,
            id = ID_DRIVE_MARKED_DELETED,
            title = localized.getString(R.string.drive_marked_deleted_title),
            text = localized.resources.getQuantityString(R.plurals.drive_marked_deleted_notice, count, count),
            info = true,
        )
    }

    /** The pairing works again. */
    fun clearPairingLost(context: Context) = clear(context, ID_PAIRING_LOST)

    /**
     * The pairing refresh cannot (or did not) keep the pairing alive and Android forgets it around [deadlineWall] (BabApps #496, design E2 §1.8). The
     * tap opens the app, where the existing "Stay paired for good?" question is offered once more.
     */
    fun noteCannotRefreshPairing(context: Context, deadlineWall: Long, @androidx.annotation.StringRes textRes: Int = R.string.g04e2_pairing_notice_text) {
        val date = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(deadlineWall))
        post(
            context,
            id = ID_PAIRING_REFRESH_FAILS,
            title = LocalizedContext.of(context).getString(R.string.g04e2_pairing_notice_title),
            // Only the first text names a date Android itself reported; the others say "may" and say what really happened (round 4, L2).
            text = LocalizedContext.of(context).getString(textRes, date),
        )
    }

    /** The same notice when no pairing time is known at all (round 4, M2): no date, no claim about a refresh. */
    fun noteCannotRefreshPairingUndated(context: Context) {
        post(
            context,
            id = ID_PAIRING_REFRESH_FAILS,
            title = LocalizedContext.of(context).getString(R.string.g04e2_pairing_notice_title),
            text = LocalizedContext.of(context).getString(R.string.g04e2_pairing_notice_undated_text),
        )
    }

    fun clearCannotRefreshPairing(context: Context) = clear(context, ID_PAIRING_REFRESH_FAILS)

    /** The pairing refresh's short listener could not be closed after its bounded tries (BabApps #496, round 2): told once; CallVault keeps trying, and the text says how to close it by hand. */
    fun noteListenerStuck(context: Context) {
        post(
            context,
            id = ID_PAIRING_LISTENER_STUCK,
            title = LocalizedContext.of(context).getString(R.string.g04e2_listener_stuck_title),
            text = LocalizedContext.of(context).getString(R.string.g04e2_listener_stuck_text),
        )
    }

    fun clearListenerStuck(context: Context) = clear(context, ID_PAIRING_LISTENER_STUCK)

    /** The recorder came up. Clears any standing warning. */
    /** Whether the recorder-down alert (4716) is on screen now; null when the notification list cannot be read. */
    fun isRecorderDownAlertShown(context: Context): Boolean? = runCatching {
        context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == ID_RECORDER_UNAVAILABLE }
    }.getOrNull()

    fun clearRecorderUnavailable(context: Context) {
        com.baba.callvault.services.recording.RecorderDownState.alerted = false
        clear(context, ID_RECORDER_UNAVAILABLE)
    }

    /**
     * Says that CallVault restarted Android's debugging service and stopped the user's Shizuku with it.
     *
     * Shizuku belongs to its own users — app managers, ad-blockers, file managers — and #39's reporter
     * could only describe this as Shizuku "disabling automatically within a second". The restart itself
     * is unavoidable (see [com.baba.callvault.integrations.adb.ShizukuChurnPolicy]); being silent about
     * it is not. Posted with its own id so it never replaces the "cannot record" warning, which is about
     * CallVault and is the more urgent of the two.
     */
    fun warnShizukuStopped(context: Context) = post(
        context,
        id = ID_SHIZUKU_STOPPED,
        quietRepeat = true,
        title = LocalizedContext.of(context).getString(R.string.notif_health_shizuku_stopped_title),
        text = LocalizedContext.of(context).getString(R.string.notif_health_shizuku_stopped_text),
    )

    /**
     * Says that Shizuku was stopped by the restart and **has been started again**.
     *
     * Good news rather than a warning, but it shares [ID_SHIZUKU_STOPPED] on purpose: the three Shizuku
     * outcomes are one story and only ever one of them is true at a time, so posting them under one id
     * means the later answer replaces the earlier one instead of stacking two contradictory lines in the
     * shade. Nothing here may take the recorder's own id — see
     * [com.baba.callvault.integrations.adb.ShizukuHealPolicy].
     */
    fun noteShizukuRestarted(context: Context) = post(
        context,
        id = ID_SHIZUKU_STOPPED,
        info = true,
        title = LocalizedContext.of(context).getString(R.string.notif_health_shizuku_restarted_title),
        text = LocalizedContext.of(context).getString(R.string.notif_health_shizuku_restarted_text),
    )

    /**
     * Says that CallVault stopped Shizuku, tried to start it again, and could not.
     *
     * The honest half of the heal. Posting "Shizuku is back" on the strength of having run its starter
     * would be the Drive-health false positive again — a claim about the present with no evidence about
     * the present — so an unverified start says so and names the one thing the user can do.
     */
    fun warnShizukuRestartFailed(context: Context) = post(
        context,
        id = ID_SHIZUKU_STOPPED,
        quietRepeat = true,
        title = LocalizedContext.of(context).getString(R.string.notif_health_shizuku_restart_failed_title),
        text = LocalizedContext.of(context).getString(R.string.notif_health_shizuku_restart_failed_text),
    )

    /**
     * Checks whether recordings are reaching Drive, and posts or clears accordingly.
     *
     * Reads the catalog rather than asking the provider: a row with a device copy and no Drive copy
     * is the symptom regardless of the cause, so this notices a sync that stopped being *attempted*
     * — which a per-upload failure handler cannot, because no upload ever runs to fail.
     *
     * Never throws. A health check that can break the caller is worse than no health check.
     */
    suspend fun checkSyncHealth(context: Context) {
        runCatching {
            val prefs = AppPreferences(context)
            // Nothing to sync, so nothing can be stalled. Also clears a warning left over from
            // before the user switched to device-only storage.
            if (prefs.getStorageTarget() == StorageTarget.LOCAL) {
                clear(context, ID_SYNC_STALLED)
                return@runCatching
            }

            // A superseded 2.5.1 original (G02-E2) is not synced on purpose, so it never counts as stalled.
            val catalogued = com.baba.callvault.data.recordings.SupersededOriginals.withoutForDisplay(context, RecordingCatalog.all(context)) { it.displayName }
            val unsynced = catalogued
                // Asked of the policy, which is where the rule can be proved without a device. An
                // import is excluded there, and that exclusion is what stops this notification
                // crying wolf — see SyncHealthPolicy.countsAsUnsynced.
                .filter {
                    SyncHealthPolicy.countsAsUnsynced(
                        displayName = it.displayName,
                        hasLocalCopy = it.localUri != null,
                        hasDriveCopy = it.driveUri != null,
                    )
                }
                .map { it.lastModified }
            // The most recent recording known to be in Drive. This is what turns "some old file has
            // no Drive copy" into "copying has stopped" — or, far more often, rules it out.
            val newestSynced = catalogued
                .filter { it.driveUri != null }
                .maxOfOrNull { it.lastModified } ?: 0L

            val stalled = SyncHealthPolicy.countStalled(
                unsynced, newestSynced, prefs.getSyncScheduleMode(), System.currentTimeMillis()
            )
            if (stalled <= 0) {
                clear(context, ID_SYNC_STALLED)
                return@runCatching
            }

            AppLogger.w(TAG, "$stalled recording(s) have not reached Drive; warning the user.")
            post(
                context,
                id = ID_SYNC_STALLED,
                quietRepeat = true,
                title = LocalizedContext.of(context).getString(R.string.notif_health_sync_title),
                // No count in the text, deliberately. It would need per-locale plural rules to
                // read properly, and it invites the wrong question — "is three bad?" — when the only
                // thing that matters is that copying has stopped. The number is in the app.
                text = LocalizedContext.of(context).getString(R.string.notif_health_sync_text)
            )
        }.onFailure { AppLogger.w(TAG, "Sync health check failed: ${it.message}") }
    }

    /**
     * Shows, or clears, that retention is keeping [keptForDrive] recordings on the phone because Drive holds no
     * proven copy of them (owner decision N3). Called after every retention sweep; logged either way.
     */
    fun updateRetentionWaitingForDrive(context: Context, keptForDrive: Int) {
        when (val action = com.baba.callvault.system.storage.RetentionDriveNotice.decide(keptForDrive)) {
            is com.baba.callvault.system.storage.RetentionDriveNotice.Action.Post -> {
                AppLogger.w(TAG, "Retention kept ${action.count} recording(s) on the phone: no proven Drive copy; notifying")
                val localized = LocalizedContext.of(context)
                post(
                    context,
                    id = ID_RETENTION_WAITING_FOR_DRIVE,
                    info = true,
                    // Round 5: posted only for calls whose Drive copy a proof in this run could not confirm; the words say that, not
                    // that a setting is wrong.
                    title = localized.resources.getQuantityString(
                        R.plurals.notif_retention_proof_failed_title, action.count, action.count,
                    ),
                    text = localized.getString(R.string.notif_retention_proof_failed_text),
                )
            }
            com.baba.callvault.system.storage.RetentionDriveNotice.Action.Clear -> {
                AppLogger.i(TAG, "Retention kept nothing for want of a Drive copy; clearing that notice")
                clear(context, ID_RETENTION_WAITING_FOR_DRIVE)
            }
        }
    }

    // POST_NOTIFICATIONS is checked explicitly rather than relying on notify()'s silent no-op, which
    // is also what satisfies the MissingPermission lint check.
    // Returns whether the notification was actually handed to the system: false without POST_NOTIFICATIONS or
    // when notify() threw (logged). Callers that remember "the user was told" must check it.
    @SuppressLint("MissingPermission")
    internal fun post(
        context: Context,
        id: Int,
        title: String,
        text: String,
        info: Boolean = false,
        quietRepeat: Boolean = false,
        publicText: String? = null,
        actionLabel: String? = null,
        extraActions: List<Pair<String, PendingIntent>> = emptyList(),
        contentIntent: PendingIntent? = null,
        tag: String? = null,
        deleteIntent: PendingIntent? = null,
        onFailure: ((Throwable) -> Unit)? = null,
        silent: Boolean = false, // BabApps #554 H-3: an outage notice updated quietly (a folded miss) never sounds
    ): Boolean {
        createChannel(context)
        val open = contentIntent ?: PendingIntent.getActivity(
            context,
            // The destination's own request code, not the notification id. Both warnings here open
            // the same place, and the id would collide with another notification's PendingIntent —
            // see NotificationDestination.requestCode for why that matters.
            NotificationDestination.Status.requestCode,
            // Component AND package, though the component alone already makes this explicit: the
            // pair is what a static analyser can see without following the constructor, and this
            // PendingIntent leaves the app inside a notification, where an implicit one would be a
            // real hole. It is immutable for the same reason.
            Intent(context, MainActivity::class.java).apply {
                setPackage(context.packageName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                // Says what the tap was about. Both of these warnings are only actionable from the
                // status card, which is the one thing Home has always been.
                putExtra(NotificationDestination.EXTRA, NotificationDestination.Status.key)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // A re-post inside the quiet window (swiped, re-posted at the next start or sweep) is silent; the last real alert's time is kept here (R31).
        val alerts = context.getSharedPreferences(ALERTS_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val alert = !silent && (!quietRepeat || HealthAlertPolicy.shouldAlert(alerts.getLong("alert_$id", 0L), now))
        val channelId = if (info) INFO_CHANNEL_ID else CHANNEL_ID
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(text)
            // The text is a sentence or two and matters more than most; collapsed to one line it
            // would lose the part that says what to actually do about it.
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(if (info) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(!alert)
        if (deleteIntent != null) builder.setDeleteIntent(deleteIntent)
        if (actionLabel != null) builder.addAction(0, actionLabel, open)
        extraActions.forEach { (label, intent) -> builder.addAction(0, label, intent) }
        if (publicText != null) {
            builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(
                NotificationCompat.Builder(context, channelId)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle(title)
                    .setContentText(publicText)
                    .build(),
            )
        }
        val notification = builder.build()
        if (!PermissionChecks.hasNotificationPermission(context)) {
            AppLogger.w(TAG, "Health notification $id not shown: notification permission is not granted")
            return false
        }
        val shown = runCatching { NotificationManagerCompat.from(context).notify(tag, id, notification) }
            .onFailure { AppLogger.w(TAG, "Failed to post health notification: ${it.message}"); onFailure?.invoke(it) }
            .isSuccess
        if (shown && quietRepeat) {
            if (alert) alerts.edit().putLong("alert_$id", now).apply()
            else AppLogger.d(TAG, "Health notification $id posted again without a sound: it alerted less than a day ago")
        }
        return shown
    }

    private fun clear(context: Context, id: Int) {
        runCatching { NotificationManagerCompat.from(context).cancel(id) }
    }

    private fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            LocalizedContext.of(context).getString(R.string.notif_health_channel),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply { setShowBadge(true) }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
        manager.createNotificationChannel(
            NotificationChannel(
                INFO_CHANNEL_ID,
                LocalizedContext.of(context).getString(R.string.notif_info_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )
    }
}
