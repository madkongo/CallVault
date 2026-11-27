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
import com.baba.callvault.integrations.adb.LoopbackBorrowPolicy
import com.baba.callvault.integrations.adb.PairingLoss
import com.baba.callvault.integrations.adb.UsbDebuggingState
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.system.health.MicPrivacy

/**
 * Which readiness notice the permanent notification shows.
 *
 * It used to have two states, ready and starting, so a recorder that could never come back said
 * "Call recorder starting up…" forever — #23, #24 and #39 all reported exactly that screen. "Starting"
 * promises it will finish, so it may only be shown while finishing is still possible.
 *
 * Standalone mode only: Shizuku mode does not run this service's readiness notice.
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

    /** Both switches off and CallVault lacks the grant to switch Wireless debugging back on. */
    NO_DEBUGGING,

    /** USB debugging is off and there is no Wi-Fi, so Wireless debugging cannot run — adbd is down. */
    NEEDS_WIFI,

    /** USB debugging keeps adbd up, but nothing to dial without Wi-Fi: no armed off-Wi-Fi listener. */
    NEEDS_WIFI_TO_RESTART,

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

    /** Recovery keeps failing for a reason these switches do not explain. */
    STUCK;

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
        ): ReadinessNotice = when {
            // Only a PROVEN "off" pauses off-Wi-Fi recording in the text. On a build that redacts the
            // setting (Android 17), an unreadable state used to read as off and told every off-Wi-Fi
            // user their recording was paused when it was not.
            // The recorder is fine but the phone's own switch silences every call; said first because it is the one thing to fix.
            ready && micOff -> MIC_OFF
            ready && offlineRecordingOn && usbDebugging.isOff -> READY_OFFLINE_PAUSED
            ready -> READY
            // The deepest cause, and proven: nothing written to the switches holds, so no other notice's advice can work.
            autoBlocked -> AUTO_BLOCKER
            // The named causes are evidence about the present, so they are shown at once rather than after
            // the failure streak, and they outrank the generic notice because they say what to do.
            // Only a positive "no Wi-Fi" counts; an unreadable state is not evidence.
            wifi == WifiState.NOT_CONNECTED && usbDebugging.isOff -> NEEDS_WIFI
            wifi == WifiState.NOT_CONNECTED && !loopbackArmed -> NEEDS_WIFI_TO_RESTART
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
            // On Wi-Fi with an unarmed listener, repeated "no connect service": the only thing left that a person can
            // do is allow the network when Android asks. Only a positive CONNECTED counts, and the user's own
            // "off" has already been named above. It outranks STUCK because it says what to do.
            wifi == WifiState.CONNECTED && noConnectService && !loopbackArmed -> WIFI_UP_ALLOW_PROMPT
            recoveryStuck -> STUCK
            else -> STARTING
        }
    }
}

/** Reads the switches and picks the strings, so the three places that post this notice cannot drift. */
object ReadinessNoticeText {

    fun current(context: Context, ready: Boolean): ReadinessNotice {
        // In Shizuku mode the debugging switches say nothing reliable — Sui needs neither — so only the
        // mode-independent notices apply there.
        val prefs = AppPreferences(context)
        val standalone = runCatching { !prefs.getPrivilegedMode().needsShizuku }.getOrDefault(true)
        val stuck = DaemonKeepAliveService.isRecoveryStuck
        // The cached reading (no I/O: this runs on the main thread); refreshed by the keep-alive tick, Home and each call start.
        val micOff = MicPrivacy.isBlocked()
        if (!standalone) {
            return when {
                ready && micOff -> ReadinessNotice.MIC_OFF
                ready -> ReadinessNotice.READY
                // Auto Blocker ends Shizuku too (its server is an adbd child): the same named cause in every mode.
                AutoBlocker.cachedVerdict().blocking -> ReadinessNotice.AUTO_BLOCKER
                stuck -> ReadinessNotice.STUCK
                else -> ReadinessNotice.STARTING
            }
        }
        return ReadinessNotice.of(
            ready = ready,
            recoveryStuck = stuck,
            usbDebugging = AdbShell.usbDebuggingState(context),
            wirelessDebuggingOn = AdbShell.isWirelessDebuggingEnabled(context),
            wifi = WifiState.of(context),
            loopbackArmed = AdbShell.isLoopbackArmed(context),
            hasGrant = AdbShell.hasWriteSecureSettings(context),
            wirelessDebuggingOffByUser = prefs.wasWirelessDebuggingTurnedOffByUser(),
            enforced = prefs.isWirelessDebuggingEnforced(),
            offlineRecordingOn = prefs.isOfflineRecordingEnabled(),
            pairingLost = PairingLoss.isLost(context),
            noConnectService = ConnectServiceBackoff.shared.noServiceRepeated(),
            autoBlocked = AutoBlocker.cachedVerdict().blocking,
            micOff = micOff,
        )
    }

    /** [text] for the notice as it stands now: reads USB debugging only for the one notice whose words depend on it. */
    @StringRes
    fun textNow(context: Context, notice: ReadinessNotice): Int =
        if (notice == ReadinessNotice.AUTO_BLOCKER) {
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

    @StringRes
    fun title(notice: ReadinessNotice): Int = when (notice) {
        ReadinessNotice.READY, ReadinessNotice.READY_OFFLINE_PAUSED -> R.string.notif_readiness_ready_title
        ReadinessNotice.STARTING -> R.string.notif_readiness_starting_title
        ReadinessNotice.NO_DEBUGGING,
        ReadinessNotice.NEEDS_WIFI,
        ReadinessNotice.NEEDS_WIFI_TO_RESTART,
        ReadinessNotice.WD_OFF_BY_USER,
        ReadinessNotice.PAIRING_LOST,
        ReadinessNotice.WIFI_UP_ALLOW_PROMPT,
        ReadinessNotice.AUTO_BLOCKER,
        ReadinessNotice.MIC_OFF,
        ReadinessNotice.STUCK -> R.string.notif_readiness_down_title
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
        ReadinessNotice.NO_DEBUGGING -> R.string.notif_readiness_no_debugging_text
        ReadinessNotice.NEEDS_WIFI -> R.string.notif_readiness_needs_wifi_text
        ReadinessNotice.NEEDS_WIFI_TO_RESTART -> R.string.notif_readiness_needs_wifi_restart_text
        ReadinessNotice.PAIRING_LOST -> R.string.notif_readiness_pairing_lost_text
        ReadinessNotice.WIFI_UP_ALLOW_PROMPT -> R.string.notif_readiness_wifi_allow_text
        ReadinessNotice.AUTO_BLOCKER -> R.string.notif_autoblocker_text
        ReadinessNotice.MIC_OFF -> R.string.notif_readiness_mic_off_text
        ReadinessNotice.STUCK -> R.string.notif_readiness_stuck_text
    }
}
