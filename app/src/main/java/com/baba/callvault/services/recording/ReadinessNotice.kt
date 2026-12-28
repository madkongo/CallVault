/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.AutoBlocker
import com.baba.callvault.integrations.adb.AutoBlockerVerdict
import com.baba.callvault.integrations.adb.ConnectServiceBackoff
import com.baba.callvault.integrations.adb.DuringCallsWdPolicy
import com.baba.callvault.integrations.adb.LoopbackBorrowPolicy
import com.baba.callvault.integrations.adb.PairingLoss
import com.baba.callvault.integrations.adb.UsbDebuggingState
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.onboarding.SetupItemsOff
import com.baba.callvault.system.health.MicPrivacy

/**
 * Which readiness notice the permanent notification shows.
 *
 * It used to have two states, ready and starting, so a recorder that could never come back said
 * "Call recorder starting up…" forever — #23, #24 and #39 all reported exactly that screen. "Starting"
 * promises it will finish, so it may only be shown while finishing is still possible.
 *
 * Most values are standalone mode's; the four SHIZUKU_* values are Shizuku mode's only ([ofShizuku], design W3-G07 §3.2).
 */
enum class ReadinessNotice {
    READY,

    /**
     * Ready, but off-Wi-Fi recording is switched on while USB debugging is off — so it cannot work (its
     * listener lives inside adbd, which Android stops off Wi-Fi without USB debugging). Calls on Wi-Fi still
     * record; it resumes by itself when USB debugging comes back.
     */
    READY_OFFLINE_PAUSED,

    /** A relaunch that can still succeed. */
    STARTING,

    /**
     * G04-E (#124, design §7.4): "Wireless debugging only during calls" is chosen and it is idle between calls. The recorder is down on purpose
     * and a call starts it, so this is ready, not a fault: no relaunch, no recorder-down alert.
     */
    ARMED_FOR_CALLS,

    /** The same mode with no Wi-Fi now: calls are recorded on Wi-Fi only, and the next Wi-Fi network is checked once. */
    ARMED_FOR_CALLS_NO_WIFI,

    /** The same mode on a Wi-Fi network that has not been judged yet (or whose identity cannot be read): a call here is not armed until it is. */
    ARMED_CHECKING,

    /**
     * The same mode on a Wi-Fi network whose identity cannot be read: it can never be judged, so a call here is not armed. Not "checking"
     * (nothing is being checked) and never ready.
     */
    ARMED_NETWORK_UNREADABLE,

    /** The same mode on a Wi-Fi network that refused Wireless debugging: a call here is not recorded until the user taps "Always allow". */
    ARMED_NEEDS_ALLOW,

    /** Both switches off and CallVault lacks the grant to switch Wireless debugging back on. */
    NO_DEBUGGING,

    /** USB debugging is off and there is no Wi-Fi, so Wireless debugging cannot run — adbd is down. */
    NEEDS_WIFI,

    /** USB debugging keeps adbd up, but nothing to dial without Wi-Fi: no armed off-Wi-Fi listener. */
    NEEDS_WIFI_TO_RESTART,

    /**
     * #391 off Wi-Fi (design W1-G04 §2.2, the default until D5): the off-Wi-Fi listener is armed but adbd itself reads stopped with USB
     * debugging on, and only a Wi-Fi switch change restarts it here. "adbd stopped and only Wi-Fi can restart it", not the generic notice.
     */
    NEEDS_WIFI_ADBD_STOPPED,

    /** The user switched Wireless debugging off and it is needed; CallVault respects that by default. */
    WD_OFF_BY_USER,

    /** Android forgot CallVault's Wireless-debugging pairing (issue #43); only pairing again fixes it. */
    PAIRING_LOST,

    /**
     * Wi-Fi is up, the recorder is down, and Wireless debugging has repeatedly offered no connect service on it
     * (BabApps item 143): Android may be waiting for a tap on "Allow wireless debugging on this network?".
     */
    WIFI_UP_ALLOW_PROMPT,

    /**
     * Samsung Auto Blocker is turning USB and Wireless debugging off (BabApps #418). Nothing CallVault writes can hold, so
     * recovery stands down until the user turns it off; the notice names it and opens its settings.
     */
    AUTO_BLOCKER,

    /**
     * The recorder is up but the quick-settings Microphone access toggle is off, which silences both sides of every call
     * (BabApps #409). Only while the recorder is ready: a recorder that is down has a more actionable notice.
     */
    MIC_OFF,

    /**
     * The recorder is up but the Phone permission was taken away after setup, so CallVault cannot see phone calls (design W3-G08 §2.2, N2-020).
     * Only while the recorder is ready and recording is active, and with phone-call recording on: a ready-variant, never a down cause.
     */
    PHONE_PERMISSION_OFF,

    /** Recovery keeps failing for a reason these switches do not explain. */
    STUCK,

    /** Shizuku mode: Shizuku is not running (or not installed), read on a worker within the last 3 min, or it just died. */
    SHIZUKU_NOT_RUNNING,

    /** Shizuku mode: Shizuku runs, but CallVault no longer has its permission. */
    SHIZUKU_NO_PERMISSION,

    /** Shizuku mode: Shizuku runs and CallVault is permitted, but the recorder service did not answer its bind. */
    SHIZUKU_NO_BIND,

    /** Shizuku mode: the recorder bound, then died again soon after, at least twice: the phone keeps stopping it. */
    SHIZUKU_KILLED;

    companion object {
        fun of(
            ready: Boolean,
            recoveryStuck: Boolean,
            usbDebugging: UsbDebuggingState,
            wirelessDebuggingOn: Boolean,
            wifi: WifiState,
            loopbackArmed: Boolean,
            hasGrant: Boolean,
            wirelessDebuggingOffByUser: Boolean,
            enforced: Boolean,
            offlineRecordingOn: Boolean,
            pairingLost: Boolean = false,
            noConnectService: Boolean = false,
            autoBlocked: Boolean = false,
            micOff: Boolean = false,
            adbdStopped: Boolean = false,
            phonePermissionOff: Boolean,
            duringCalls: Boolean = false,
            /** The current network's trust as the worker last read it; null when not known. "Ready" needs [DuringCallsWdPolicy.Trust.TRUSTED] (a claim about now). */
            duringCallsTrust: DuringCallsWdPolicy.Trust? = null,
            /** On Wi-Fi whose identity cannot be read (the worker could not tell it from another): never judged, so never ready and never "checking". */
            duringCallsNetworkUnreadable: Boolean = false,
        ): ReadinessNotice = when {
            // Only a PROVEN "off" pauses off-Wi-Fi recording in the text. On a build that redacts the
            // setting (Android 17), an unreadable state used to read as off and told every off-Wi-Fi
            // user their recording was paused when it was not.
            // The recorder is fine but the phone's own switch silences every call; said first because it is the one thing to fix.
            ready && micOff -> MIC_OFF
            // The recorder is fine but the Phone permission was taken away after setup: phone calls cannot be seen (G08-A1, N2-020).
            ready && phonePermissionOff -> PHONE_PERMISSION_OFF
            ready && offlineRecordingOn && usbDebugging.isOff -> READY_OFFLINE_PAUSED
            ready -> READY
            // The deepest cause, and proven: nothing written to the switches holds, so no other notice's advice can work.
            autoBlocked -> AUTO_BLOCKER
            // G04-E (#124): without the grant nothing can switch Wireless debugging on for a call, whatever the Wi-Fi says (a backup restore can bring the choice to such a phone).
            duringCalls && !hasGrant && usbDebugging.isOff && !wirelessDebuggingOn -> NO_DEBUGGING
            // G04-E (#124): the mode's idle state outranks the Wi-Fi notices (between calls nothing needs the network) but not what makes arming impossible.
            duringCalls && wifi == WifiState.NOT_CONNECTED && !pairingLost -> ARMED_FOR_CALLS_NO_WIFI
            // The named causes are evidence about the present, so they are shown at once rather than after
            // the failure streak, and they outrank the generic notice because they say what to do.
            // Only a positive "no Wi-Fi" counts; an unreadable state is not evidence.
            wifi == WifiState.NOT_CONNECTED && usbDebugging.isOff -> NEEDS_WIFI
            wifi == WifiState.NOT_CONNECTED && !loopbackArmed -> NEEDS_WIFI_TO_RESTART
            // The armed listener lives inside adbd: with adbd stopped it answers nothing, and only Wi-Fi can restart adbd (#391).
            wifi == WifiState.NOT_CONNECTED && adbdStopped -> NEEDS_WIFI_ADBD_STOPPED
            // After the Wi-Fi notices (pairing again needs Wi-Fi), before the switches: with the pairing gone
            // nothing the switches offer can bring the recorder back.
            pairingLost -> PAIRING_LOST
            usbDebugging.isOff && !wirelessDebuggingOn && !hasGrant -> NO_DEBUGGING
            // Needed only when nothing else can be dialled: USB debugging with an armed listener restarts
            // the recorder without it, and an unarmed listener CallVault may borrow the switch to re-arm
            // is not a dead end either — saying it is, is what deadlocked a phone after a reboot on
            // 2026-09-19 (the keep-alive stands down on this notice). See [LoopbackBorrowPolicy].
            !wirelessDebuggingOn && wirelessDebuggingOffByUser && !enforced &&
                !(usbDebugging.isOn && loopbackArmed) &&
                !LoopbackBorrowPolicy.mayBorrow(offlineRecordingOn, usbDebugging.isOn, loopbackArmed) -> WD_OFF_BY_USER
            // G04-E (#124): below the user's own off and a missing grant (those make arming impossible), above the generic down causes.
            // "Ready" only on a network that is known to allow it; an unjudged one is being checked, a refused one needs the user.
            duringCalls && !pairingLost && duringCallsNetworkUnreadable && wifi == WifiState.CONNECTED -> ARMED_NETWORK_UNREADABLE
            duringCalls && !pairingLost -> when (duringCallsTrust) {
                DuringCallsWdPolicy.Trust.TRUSTED -> ARMED_FOR_CALLS
                DuringCallsWdPolicy.Trust.REFUSED -> ARMED_NEEDS_ALLOW
                DuringCallsWdPolicy.Trust.NEVER_PROBED, null -> ARMED_CHECKING
            }
            // On Wi-Fi with an unarmed listener, repeated "no connect service": the only thing left that a person can
            // do is allow the network when Android asks. Only a positive CONNECTED counts, and the user's own
            // "off" has already been named above. It outranks STUCK because it says what to do.
            wifi == WifiState.CONNECTED && noConnectService && !loopbackArmed -> WIFI_UP_ALLOW_PROMPT
            recoveryStuck -> STUCK
            else -> STARTING
        }

        /**
         * #115 / G04-D: the recorder is connected NOW, but its only transport is Wireless debugging, Wi-Fi is positively gone and
         * USB debugging is proven off. Android then stops adbd (the off-Wi-Fi listener lives inside it too), the recorder goes with
         * it, and nothing can bring it back without Wi-Fi: Ready would be a lie by the next call. A ready-family notice becomes
         * [NEEDS_WIFI], the words of the down case. Kept apart from [of] so that "ready wins over every cause" stays true there.
         * Only a PROVEN off and a positive "no Wi-Fi" count: an unreadable state (Android 17 redacts it) names nothing and changes nothing.
         */
        fun honestAboutWifi(notice: ReadinessNotice, wifi: WifiState, usbDebugging: UsbDebuggingState): ReadinessNotice =
            if (notice in READY_FAMILY && wifi == WifiState.NOT_CONNECTED && usbDebugging.isOff) NEEDS_WIFI else notice

        /** The notices of "only during calls" between calls: the recorder is down on purpose, so no recorder-down alert and no Home down card. */
        val DURING_CALLS_IDLE = setOf(ARMED_FOR_CALLS, ARMED_FOR_CALLS_NO_WIFI, ARMED_CHECKING, ARMED_NETWORK_UNREADABLE, ARMED_NEEDS_ALLOW)

        private val READY_FAMILY = setOf(READY, READY_OFFLINE_PAUSED, MIC_OFF, PHONE_PERMISSION_OFF)

        /**
         * Shizuku mode's table (design W3-G07 §3.2), first match wins. [status] is the cached reading, null when unknown (stale or
         * never read): unknown names no Shizuku cause. [shizukuDied] is Shizuku's binder-death event, newer than any read.
         * KILLED outranks NO_BIND: a phone that bound and then lost it has proven it can bind.
         */
        fun ofShizuku(
            ready: Boolean,
            micOff: Boolean,
            phonePermissionOff: Boolean,
            autoBlocked: Boolean,
            status: com.baba.callvault.server.ShizukuStatus?,
            counts: com.baba.callvault.server.ShizukuRecorderHealth.Counts,
            shizukuDied: Boolean,
            recoveryStuck: Boolean,
            probeStoodDown: Boolean = false,
        ): ReadinessNotice = when {
            ready && micOff -> MIC_OFF
            ready && phonePermissionOff -> PHONE_PERMISSION_OFF
            // The probe retired the host 3 times this boot (G05-D §16.1): "ready" by ping, but this phone keeps stopping it. Above READY.
            ready && probeStoodDown -> SHIZUKU_KILLED
            ready -> READY
            // Auto Blocker ends Shizuku too (its server is an adbd child): the same named cause in every mode.
            autoBlocked -> AUTO_BLOCKER
            shizukuDied -> SHIZUKU_NOT_RUNNING
            status == com.baba.callvault.server.ShizukuStatus.NOT_INSTALLED ||
                status == com.baba.callvault.server.ShizukuStatus.NOT_RUNNING -> SHIZUKU_NOT_RUNNING
            status == com.baba.callvault.server.ShizukuStatus.NO_PERMISSION -> SHIZUKU_NO_PERMISSION
            status == com.baba.callvault.server.ShizukuStatus.READY && counts.deathsAfterBind >= KILLED_AFTER_DEATHS -> SHIZUKU_KILLED
            status == com.baba.callvault.server.ShizukuStatus.READY && counts.bindTimeouts >= NO_BIND_AFTER_TIMEOUTS -> SHIZUKU_NO_BIND
            recoveryStuck -> STUCK
            else -> STARTING
        }

        /** Quick deaths after a bind before the phone is said to keep stopping the recorder: one can be a single kill. */
        const val KILLED_AFTER_DEATHS = 2

        /** Bind failures in a row before Shizuku is said not to start the recorder: one slow bind after a boot is normal (r2 L5). */
        const val NO_BIND_AFTER_TIMEOUTS = 2
    }
}

/** An event newer than any cached reading, passed by the surface that saw it (design W3-G07 §3.2). */
enum class CauseHint { SHIZUKU_DIED }

/** Reads the switches and picks the strings, so the three places that post this notice cannot drift. */
object ReadinessNoticeText {

    fun current(context: Context, ready: Boolean, hint: CauseHint? = null): ReadinessNotice {
        // In Shizuku mode the debugging switches say nothing reliable — Sui needs neither — so only the
        // mode-independent notices apply there.
        val prefs = AppPreferences(context)
        val standalone = runCatching { !prefs.getPrivilegedMode().needsShizuku }.getOrDefault(true)
        // The streak of the mode in use: Shizuku failures never mark built-in mode stuck, and the reverse (§3.2).
        val stuck = DaemonKeepAliveService.isRecoveryStuck(shizukuMode = !standalone)
        // The cached reading (no I/O: this runs on the main thread); refreshed by the keep-alive tick, Home and each call start.
        val micOff = MicPrivacy.isBlocked()
        // The one reader of the lost-permission fact (G08-A1): only a proven denial, while recording is ACTIVE; unknown reads as not off.
        // Only the ready notices use it, so a recorder that is down keeps its own cause (design §2.2, L3).
        val phonePermissionOff = ready && SetupItemsOff.required(context) == true
        if (!standalone) {
            return ReadinessNotice.ofShizuku(
                ready = ready,
                micOff = micOff,
                phonePermissionOff = phonePermissionOff,
                autoBlocked = AutoBlocker.cachedVerdict().blocking,
                status = com.baba.callvault.server.ShizukuStatusCache.fresh(android.os.SystemClock.elapsedRealtime()),
                counts = com.baba.callvault.server.ShizukuRecorderHealth.counts(),
                shizukuDied = hint == CauseHint.SHIZUKU_DIED,
                recoveryStuck = stuck,
                probeStoodDown = com.baba.callvault.server.ShizukuRecorderHealth.probeStoodDown(),
            )
        }
        val usbDebugging = AdbShell.usbDebuggingState(context)
        val wifi = WifiState.of(context)
        val notice = ReadinessNotice.of(
            ready = ready,
            recoveryStuck = stuck,
            usbDebugging = usbDebugging,
            wirelessDebuggingOn = AdbShell.isWirelessDebuggingEnabled(context),
            wifi = wifi,
            loopbackArmed = AdbShell.isLoopbackArmed(context),
            hasGrant = AdbShell.hasWriteSecureSettings(context),
            wirelessDebuggingOffByUser = prefs.wasWirelessDebuggingTurnedOffByUser(),
            enforced = prefs.isWirelessDebuggingEnforced(),
            offlineRecordingOn = prefs.isOfflineRecordingEnabled(),
            pairingLost = PairingLoss.isLost(context),
            noConnectService = ConnectServiceBackoff.shared.noServiceRepeated(),
            autoBlocked = AutoBlocker.cachedVerdict().blocking,
            micOff = micOff,
            adbdStopped = runCatching { AdbShell.adbdState() == com.baba.callvault.integrations.adb.AdbdState.STOPPED }.getOrDefault(false),
            phonePermissionOff = phonePermissionOff,
            duringCalls = com.baba.callvault.integrations.adb.DuringCallsWd.isActive(context),
            duringCallsTrust = com.baba.callvault.integrations.adb.DuringCallsWd.trustNow(),
            duringCallsNetworkUnreadable = com.baba.callvault.integrations.adb.DuringCallsWd.networkUnreadableNow(),
        )
        return ReadinessNotice.honestAboutWifi(notice, wifi, usbDebugging)
    }

    /** BabApps #554: [title] as it stands now: the NEEDS_WIFI_TO_RESTART split (S-4/S-5) and D2 (S-12). */
    @StringRes
    fun titleNow(context: Context, notice: ReadinessNotice): Int = when (notice) {
        ReadinessNotice.NEEDS_WIFI_TO_RESTART -> ReadinessWifiWords.restartTitle(restartWords(context)) ?: title(notice)
        ReadinessNotice.WIFI_UP_ALLOW_PROMPT -> R.string.readiness_allow_wifi_title
        else -> title(notice)
    }

    private fun restartWords(context: Context): ReadinessWifiWords.RestartWords =
        runCatching { ReadinessWifiWords.restartWordsNow(context, AppPreferences(context).isOfflineRecordingEnabled()) }
            .getOrDefault(ReadinessWifiWords.RestartWords.NO_PROOF)

    /** [text] for the notice as it stands now: reads USB debugging only for the one notice whose words depend on it. */
    @StringRes
    fun textNow(context: Context, notice: ReadinessNotice): Int =
        if (notice == ReadinessNotice.NEEDS_WIFI_TO_RESTART) {
            ReadinessWifiWords.restartText(restartWords(context)) ?: text(notice)
        } else if (notice == ReadinessNotice.WIFI_UP_ALLOW_PROMPT) {
            R.string.readiness_allow_wifi_text
        } else if (notice == ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED && com.baba.callvault.integrations.adb.UsbHoldsAdbdProbe.showsAdvice(context)) {
            R.string.readiness_usb_not_holding_text // #681: USB debugging does not hold adbd up on this phone
        } else if (notice == ReadinessNotice.AUTO_BLOCKER) {
            // Said as a fact only where the key was read; the paired off is worded as what CallVault sees. Cached: this runs on main.
            if (AutoBlocker.cachedVerdict() != AutoBlockerVerdict.CONFIRMED) R.string.notif_autoblocker_maybe_text else R.string.notif_autoblocker_text
        } else if (notice == ReadinessNotice.WD_OFF_BY_USER) {
            text(
                notice,
                usbDebuggingOn = runCatching { AdbShell.usbDebuggingState(context).isOn }.getOrDefault(false),
                askingWho = runCatching { com.baba.callvault.integrations.adb.WdLedger.of(context).wish == com.baba.callvault.integrations.adb.UserWdWish.ASKING }.getOrDefault(false),
            )
        } else {
            text(notice)
        }

    /**
     * The words of a recorder-down alert (design W3-G07 §3.1): the notice's own text for a named cause; for no named cause
     * (STARTING, STUCK) or an unreadable one (null), the generic sentence that is true for every cause, in every mode.
     */
    @StringRes
    fun downTextNow(context: Context, notice: ReadinessNotice?): Int = when (notice) {
        null, ReadinessNotice.STARTING, ReadinessNotice.STUCK -> R.string.notif_health_down_generic_text
        else -> textNow(context, notice)
    }

    @StringRes
    fun title(notice: ReadinessNotice): Int = when (notice) {
        ReadinessNotice.READY, ReadinessNotice.READY_OFFLINE_PAUSED,
        ReadinessNotice.ARMED_FOR_CALLS, ReadinessNotice.ARMED_FOR_CALLS_NO_WIFI -> R.string.notif_readiness_ready_title
        // True whether or not app calls record, and the one title every surface uses (G08-A1 design §2.2).
        ReadinessNotice.PHONE_PERMISSION_OFF -> R.string.notif_readiness_phone_off_title
        ReadinessNotice.STARTING, ReadinessNotice.ARMED_CHECKING -> R.string.notif_readiness_starting_title
        ReadinessNotice.ARMED_NEEDS_ALLOW,
        ReadinessNotice.ARMED_NETWORK_UNREADABLE,
        ReadinessNotice.NO_DEBUGGING,
        ReadinessNotice.NEEDS_WIFI,
        ReadinessNotice.NEEDS_WIFI_TO_RESTART,
        ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED,
        ReadinessNotice.WD_OFF_BY_USER,
        ReadinessNotice.PAIRING_LOST,
        ReadinessNotice.WIFI_UP_ALLOW_PROMPT,
        ReadinessNotice.AUTO_BLOCKER,
        ReadinessNotice.MIC_OFF,
        ReadinessNotice.STUCK,
        ReadinessNotice.SHIZUKU_NOT_RUNNING,
        ReadinessNotice.SHIZUKU_NO_PERMISSION,
        ReadinessNotice.SHIZUKU_NO_BIND,
        ReadinessNotice.SHIZUKU_KILLED -> R.string.notif_readiness_down_title
    }

    @StringRes
    fun text(notice: ReadinessNotice, usbDebuggingOn: Boolean = false, askingWho: Boolean = false): Int = when (notice) {
        ReadinessNotice.READY -> R.string.notif_readiness_ready_text
        ReadinessNotice.READY_OFFLINE_PAUSED -> R.string.notif_readiness_offline_paused_text
        // With USB debugging already on, "turn on USB debugging" is no fix: the way back is the switch itself, or
        // "Keep recording off Wi-Fi" (which lets CallVault borrow it). Text only; no relaunch rule reads this.
        // Asked, not told: while nothing proves who switched it off, the words do not say "you turned it off" (BabApps #434).
        ReadinessNotice.WD_OFF_BY_USER ->
            if (askingWho) R.string.notif_readiness_wd_off_asking_text else if (usbDebuggingOn) R.string.notif_readiness_wd_off_by_user_usb_on_text else R.string.notif_readiness_wd_off_by_user_text
        ReadinessNotice.STARTING -> R.string.notif_readiness_starting_text
        ReadinessNotice.ARMED_FOR_CALLS -> R.string.g04e_notif_armed_text
        ReadinessNotice.ARMED_CHECKING -> R.string.g04e_notif_armed_checking_text
        ReadinessNotice.ARMED_NEEDS_ALLOW -> R.string.g04e_notif_armed_allow_text
        ReadinessNotice.ARMED_NETWORK_UNREADABLE -> R.string.g04e_notif_armed_unreadable_text
        ReadinessNotice.ARMED_FOR_CALLS_NO_WIFI -> R.string.g04e_notif_armed_no_wifi_text
        ReadinessNotice.NO_DEBUGGING -> R.string.notif_readiness_no_debugging_text
        ReadinessNotice.NEEDS_WIFI -> R.string.notif_readiness_needs_wifi_text
        ReadinessNotice.NEEDS_WIFI_TO_RESTART -> R.string.notif_readiness_needs_wifi_restart_text
        ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED -> R.string.notif_readiness_needs_wifi_adbd_stopped_text
        ReadinessNotice.PAIRING_LOST -> R.string.notif_readiness_pairing_lost_text
        ReadinessNotice.WIFI_UP_ALLOW_PROMPT -> R.string.notif_readiness_wifi_allow_text
        ReadinessNotice.AUTO_BLOCKER -> R.string.notif_autoblocker_text
        ReadinessNotice.MIC_OFF -> R.string.notif_readiness_mic_off_text
        ReadinessNotice.PHONE_PERMISSION_OFF -> R.string.notif_readiness_phone_off_text
        ReadinessNotice.STUCK -> R.string.notif_readiness_stuck_text
        // Texts verbatim from design W3-G07 §3.2; no maker list: the words follow what was measured on this phone.
        ReadinessNotice.SHIZUKU_NOT_RUNNING -> R.string.notif_health_recorder_text_shizuku
        ReadinessNotice.SHIZUKU_NO_PERMISSION -> R.string.notif_readiness_shizuku_no_permission_text
        ReadinessNotice.SHIZUKU_NO_BIND -> R.string.notif_readiness_shizuku_no_bind_text
        ReadinessNotice.SHIZUKU_KILLED -> R.string.notif_readiness_shizuku_killed_text
    }
}
