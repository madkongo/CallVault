/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.core.app.NotificationManagerCompat
import com.baba.callvault.R
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines

/**
 * Things the phone can do to CallVault that stop a call being recorded, though every setting inside the app
 * looks right (R5). Declaration order is the order the Home card names them.
 *
 * [inNotice] is false for notifications being off: a notification cannot announce that notifications are off.
 * [urgent] reasons are told at once, not at the next daily check (the Phone permission is the only one: no call is recorded without it).
 */
enum class RiskReason(
    val inNotice: Boolean,
    /** The short phrase: a bullet in the background notice, and the name in "1 more: ...". */
    @param:StringRes val shortTextRes: Int,
    /** The sentence on the Home card when this is the first reason. */
    @param:StringRes val lineTextRes: Int,
    /** The label on the button that opens the right system screen. */
    @param:StringRes val fixTextRes: Int,
    val urgent: Boolean = false,
) {
    /**
     * The Phone permission was taken away after setup, with phone calls on and recording ACTIVE ([com.baba.callvault.onboarding.SetupItemsOff]).
     * The words are 4720's and Home's own, so one sentence says it on every surface (G08-A, M1).
     */
    PHONE_PERMISSION_OFF(
        true, R.string.notif_readiness_phone_off_title, R.string.notif_readiness_phone_off_text, R.string.risk_fix_phone_permission, urgent = true,
    ),

    BATTERY_LIMITS(true, R.string.risk_short_battery, R.string.risk_line_battery, R.string.risk_fix_battery),
    BACKGROUND_RESTRICTED(true, R.string.risk_short_restricted, R.string.risk_line_restricted, R.string.risk_fix_restricted),
    APP_HIBERNATION(true, R.string.risk_short_hibernation, R.string.risk_line_hibernation, R.string.risk_fix_hibernation),
    NOTIFICATIONS_OFF(false, R.string.risk_short_notifications, R.string.risk_line_notifications, R.string.risk_fix_notifications),

    /** The error or health-warning channel, or the group they sit in, is blocked: a call that is not recorded would not be announced (N2-089). */
    ALERTS_OFF(true, R.string.risk_short_alerts_off, R.string.risk_line_alerts_off, R.string.risk_fix_alerts_off),

    /** A saved custom http server waits for the user's OK on this network; transcripts are not sent until it is given (G13-A, first start). Home only. */
    HTTP_OK_NEEDED(false, R.string.risk_short_http_ok, R.string.risk_line_http_ok, R.string.risk_fix_http_ok),

    /** The microphone indicator is held by another process (stuck-mic heal, GitHub #92). Its own notification is separate. */
    MIC_HELD_BY_OTHER(false, R.string.risk_short_mic_held, R.string.risk_line_mic_held, R.string.risk_fix_mic_check),

    /** The recorder could not restart itself to clear the microphone indicator, three attempts in a row. */
    MIC_RESTART_FAILED(false, R.string.risk_short_mic_restart, R.string.risk_line_mic_restart, R.string.risk_fix_mic_check),

    /** The app's own call capture is still running after the call (never worded as another process holding the microphone). */
    MIC_OWN_CAPTURE(false, R.string.risk_short_mic_own, R.string.risk_line_mic_own, R.string.risk_fix_mic_check),
}

/**
 * Reads and decides the [RiskReason]s. One place, used by the Home card and by the background notice, so the two
 * can never disagree. Every read fails safe: an exception is logged and that reason is UNKNOWN, never "not holding" (it keeps a posted notice).
 */
object RecordingRiskReasons {

    private const val TAG = "CV:RiskCheck"

    /** One reading of the phone. true = the risk holds, false = it does not, null = it could not be read. */
    data class Reading(
        val batteryLimited: Boolean?,
        val backgroundRestricted: Boolean?,
        val hibernation: Boolean?,
        val notificationsOff: Boolean?,
        /** What the stuck-microphone heal last failed at, as far as the user is shown it. */
        val micProblem: MicProblemRead = MicProblemRead.Known(null),
        /** An alert channel is blocked (G12-C); a default of "not blocked" keeps a reading that does not know the field as it was. */
        val alertsOff: Boolean? = false,
        /** A saved custom http server needs the user's OK (the first-start card); null when its state could not be read. */
        val httpOkNeeded: Boolean? = false,
        /** The Phone permission is proven off (G08-A2); a default of "not off" keeps a reading that does not know the field as it was. null = unreadable. */
        val phonePermissionOff: Boolean? = false,
    )

    /** The stuck-microphone problem as read: a value (possibly none), or unreadable (never the same as none). */
    sealed interface MicProblemRead {
        data class Known(val shown: com.baba.callvault.services.recording.MicHealProblem.Shown?) : MicProblemRead
        data object Unreadable : MicProblemRead
    }

    fun micUnreadable(reading: Reading): Boolean = reading.micProblem is MicProblemRead.Unreadable

    /** What Home's card shows: [reasons] in priority order, and the [unchecked] ones among them that could not be re-read. */
    data class CardRisk(val reasons: List<RiskReason>, val unchecked: Set<RiskReason>)

    /**
     * The card and the notice agree (G12-A3, review M8): a reason that was posted and cannot be read now stays on the card,
     * marked unchecked. A reason never posted and unreadable is not shown.
     */
    fun forCard(reading: Reading, posted: Set<RiskReason>): CardRisk {
        val holding = fromReading(reading).toSet()
        val carried = (posted intersect unknownForNotice(reading)) - holding
        return CardRisk(RiskReason.values().filter { it in holding || it in carried }, carried)
    }

    /** The notice-eligible reasons whose read failed. Notifications (never in a notice) and parked hibernation do not count. */
    fun unknownForNotice(reading: Reading): Set<RiskReason> = buildSet {
        if (reading.phonePermissionOff == null) add(RiskReason.PHONE_PERMISSION_OFF)
        if (reading.batteryLimited == null) add(RiskReason.BATTERY_LIMITS)
        if (reading.backgroundRestricted == null) add(RiskReason.BACKGROUND_RESTRICTED)
        if (COUNT_HIBERNATION && reading.hibernation == null) add(RiskReason.APP_HIBERNATION)
        if (reading.alertsOff == null) add(RiskReason.ALERTS_OFF)
    }

    /** Which read failed, as a constant (an always-on line carries the name, never text). */
    enum class RiskRead { BATTERY_EXEMPTION, BACKGROUND_RESTRICTION, STANDBY_BUCKET, APP_HIBERNATION, NOTIFICATIONS, MIC_PROBLEM, ALERT_CHANNELS, PHONE_PERMISSION }

    /** The class of the last failure logged for each read; a read that works again forgets it, so a new failure logs again. */
    private val loggedFailures = java.util.concurrent.ConcurrentHashMap<RiskRead, String>()

    internal fun forgetReadFailuresForTest() = loggedFailures.clear()

    private fun readFailed(context: Context, what: RiskRead, e: Exception) {
        val failure = e.javaClass.simpleName
        if (loggedFailures.put(what, failure) == failure) return
        runCatching { com.baba.callvault.integrations.adb.TransportTimeline.event(context, SafeLine.of(KeepAliveLines.RISK_READ_UNKNOWN, Arg.code(what), Arg.cls(e))) }
    }

    /**
     * "Pause app activity if unused" is PARKED (owner, 2026-11-21): it is on by default on almost every phone, and the
     * always-running keep-alive service is what stops Android pausing CallVault (see KeepAlivePolicy), so counting it
     * turned nearly every card amber for nothing. Still read and logged; flip this to bring it back.
     */
    internal const val COUNT_HIBERNATION = false

    /** The reasons that hold, in priority order. An unreadable value does not hold. */
    fun fromReading(reading: Reading): List<RiskReason> = listOfNotNull(
        RiskReason.PHONE_PERMISSION_OFF.takeIf { reading.phonePermissionOff == true },
        RiskReason.BATTERY_LIMITS.takeIf { reading.batteryLimited == true },
        RiskReason.BACKGROUND_RESTRICTED.takeIf { reading.backgroundRestricted == true },
        RiskReason.APP_HIBERNATION.takeIf { COUNT_HIBERNATION && reading.hibernation == true },
        RiskReason.NOTIFICATIONS_OFF.takeIf { reading.notificationsOff == true },
        RiskReason.ALERTS_OFF.takeIf { reading.alertsOff == true },
        RiskReason.HTTP_OK_NEEDED.takeIf { reading.httpOkNeeded == true },
        when ((reading.micProblem as? MicProblemRead.Known)?.shown) {
            com.baba.callvault.services.recording.MicHealProblem.Shown.HELD_BY_OTHER -> RiskReason.MIC_HELD_BY_OTHER
            com.baba.callvault.services.recording.MicHealProblem.Shown.RESTART_FAILED -> RiskReason.MIC_RESTART_FAILED
            com.baba.callvault.services.recording.MicHealProblem.Shown.OWN_CAPTURE -> RiskReason.MIC_OWN_CAPTURE
            null -> null
        },
    )

    /** What the background notice may announce. */
    fun forNotice(reasons: List<RiskReason>): List<RiskReason> = reasons.filter { it.inNotice }

    /**
     * What Home's status card shows as risk: only when it would otherwise say ready. A real error, a user stop,
     * a warm-up, or a failed or missed call already on the card is never replaced by this.
     */
    fun forHero(statusIsReady: Boolean, healthIsProblem: Boolean, reasons: List<RiskReason>): List<RiskReason> =
        if (statusIsReady && !healthIsProblem) reasons else emptyList()

    /** Reads the phone and returns the reasons that hold. Never throws. */
    fun read(context: Context): List<RiskReason> = fromReading(readRaw(context))

    /** Each read on its own, so one failing leaves the others standing. Never throws. */
    fun readRaw(context: Context): Reading = readerOverride?.invoke(context) ?: readNow(context)

    /** Test seam: replaces the phone reads (the Home wiring test hands in a reading). Null in production. */
    @Volatile internal var readerOverride: ((Context) -> Reading)? = null

    private fun readNow(context: Context): Reading = Reading(
        batteryLimited = safeRead(context, RiskRead.BATTERY_EXEMPTION) { !PermissionChecks.hasBatteryExemption(context) },
        backgroundRestricted = readBackgroundRestricted(context),
        phonePermissionOff = readPhonePermissionOff(context),
        hibernation = safeRead(context, RiskRead.APP_HIBERNATION) {
            // Android 11+: "Pause app activity if unused". Not whitelisted = Android may reset the app's permissions
            // and stop it when it is not opened for months.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) !context.packageManager.isAutoRevokeWhitelisted else null
        },
        notificationsOff = safeRead(context, RiskRead.NOTIFICATIONS) { !NotificationManagerCompat.from(context).areNotificationsEnabled() },
        alertsOff = readAlertChannels(context),
        httpOkNeeded = com.baba.callvault.system.net.HttpOkFirstStart.shown(context),
        micProblem = try {
            MicProblemRead.Known(
                com.baba.callvault.services.recording.MicHealProblem.shown(
                    com.baba.callvault.services.recording.MicHealProblem.decode(com.baba.callvault.data.AppPreferences(context).getMicHealProblem()),
                ),
            ).also { loggedFailures.remove(RiskRead.MIC_PROBLEM) }
        } catch (e: Exception) {
            readFailed(context, RiskRead.MIC_PROBLEM, e)
            MicProblemRead.Unreadable
        },
    )

    /** The Phone permission as a tri-state: true only for a proven loss ([com.baba.callvault.onboarding.SetupItemsOff.required]), null when unknown. */
    internal fun readPhonePermissionOff(context: Context): Boolean? =
        safeRead(context, RiskRead.PHONE_PERMISSION) { com.baba.callvault.onboarding.SetupItemsOff.required(context) }

    /**
     * "Restricted" is the flag the app-info page shows (the user's choice) or the RESTRICTED standby bucket (what Android does to an unused app); either
     * stops the background work (R7, #364). Samsung's deep sleep is not claimed.
     */
    private fun readBackgroundRestricted(context: Context): Boolean? {
        val flag = safeRead(context, RiskRead.BACKGROUND_RESTRICTION) {
            context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
        }
        val bucket = safeRead(context, RiskRead.STANDBY_BUCKET) {
            context.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket?.let(::isRestrictedBucket)
        }
        return restrictedFrom(flag, bucket)
    }

    /** True if either read says restricted, false only when both read false, otherwise unknown. */
    internal fun restrictedFrom(flag: Boolean?, bucketRestricted: Boolean?): Boolean? = when {
        flag == true || bucketRestricted == true -> true
        flag == false && bucketRestricted == false -> false
        else -> null
    }

    /** Only the RESTRICTED bucket; NEVER (50) is "not started by the user yet" and is not this. */
    internal fun isRestrictedBucket(bucket: Int): Boolean = bucket == UsageStatsManager.STANDBY_BUCKET_RESTRICTED

    /** The alert-channel read as a tri-state; a failed read is unknown, said once per change like every other read. */
    private fun readAlertChannels(context: Context): Boolean? {
        val read = ChannelState.read(context)
        return when (read.alertsOff) {
            ChannelState.AlertsOff.HOLDS -> true.also { loggedFailures.remove(RiskRead.ALERT_CHANNELS) }
            ChannelState.AlertsOff.NOT_HOLDING -> false.also { loggedFailures.remove(RiskRead.ALERT_CHANNELS) }
            ChannelState.AlertsOff.UNKNOWN -> {
                AppLogger.w(TAG, "Could not read the alert channels, treated as unknown: ${read.failure?.javaClass?.simpleName}")
                read.failure?.let { readFailed(context, RiskRead.ALERT_CHANNELS, it) }
                null
            }
        }
    }

    private fun safeRead(context: Context, what: RiskRead, read: () -> Boolean?): Boolean? = try {
        read().also { loggedFailures.remove(what) }
    } catch (e: Exception) {
        AppLogger.w(TAG, "Could not read $what, treated as unknown: ${e.javaClass.simpleName}")
        readFailed(context, what, e)
        null
    }

    /** The system screen that fixes [reason]. Never changes a setting by itself. */
    fun fixIntent(context: Context, reason: RiskReason): Intent = when (reason) {
        RiskReason.BATTERY_LIMITS -> ForegroundStartGuard.bestBatteryIntent(context)
        RiskReason.PHONE_PERMISSION_OFF, RiskReason.BACKGROUND_RESTRICTED -> ForegroundStartGuard.appSettingsIntent(context)
        RiskReason.APP_HIBERNATION -> {
            val pause = Intent(Intent.ACTION_AUTO_REVOKE_PERMISSIONS)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val handled = runCatching { pause.resolveActivity(context.packageManager) != null }.getOrDefault(false)
            if (handled) pause else ForegroundStartGuard.appSettingsIntent(context)
        }
        // These two are fixed by checking again, not by a system screen ([launchFix]); the app's own page is only a fallback.
        RiskReason.MIC_HELD_BY_OTHER, RiskReason.MIC_RESTART_FAILED, RiskReason.MIC_OWN_CAPTURE -> ForegroundStartGuard.appSettingsIntent(context)
        RiskReason.NOTIFICATIONS_OFF ->
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        RiskReason.ALERTS_OFF -> alertsFixIntent(context)
        // The same place the not-transcribed notice opens: Settings at the transcription group, where the OK is given.
        RiskReason.HTTP_OK_NEEDED ->
            Intent(context, com.baba.callvault.MainActivity::class.java).setPackage(context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(com.baba.callvault.ui.navigation.NotificationDestination.EXTRA, com.baba.callvault.ui.navigation.NotificationDestination.HttpOk.key)
    }

    /** The blocked channel's own settings page, or the app's notification settings when only the group is blocked. */
    private fun alertsFixIntent(context: Context): Intent {
        val appPage = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val s = ChannelState.read(context).snapshot ?: return appPage
        val blocked = when {
            s.errorImportance == android.app.NotificationManager.IMPORTANCE_NONE -> com.baba.callvault.services.recording.RecordingNotificationHelper.CHANNEL_ID_ERROR
            s.healthImportance == android.app.NotificationManager.IMPORTANCE_NONE -> SilentFailureNotifier.CHANNEL_ID
            else -> return appPage
        }
        return Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, blocked)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Opens the fix, falling back to the app's own settings page. A failure is logged, never thrown. */
    fun launchFix(context: Context, reason: RiskReason) {
        if (reason == RiskReason.MIC_HELD_BY_OTHER || reason == RiskReason.MIC_RESTART_FAILED || reason == RiskReason.MIC_OWN_CAPTURE) {
            // "Check again": runs the stuck-microphone check now, in the background. No system screen to open.
            com.baba.callvault.services.recording.MicOpAutoHeal.checkAgain(context)
            return
        }
        try {
            context.startActivity(fixIntent(context, reason))
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not open the fix for $reason, trying app settings: ${e.message}")
            try {
                context.startActivity(ForegroundStartGuard.appSettingsIntent(context))
            } catch (e2: Exception) {
                AppLogger.w(TAG, "Could not open app settings either: ${e2.message}")
            }
        }
    }
}
