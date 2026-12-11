/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * Who switched Wireless debugging off. Only [USER] may make CallVault hold back from switching it on again.
 *
 * Android writes the switch to 0 itself in two cases measured on 2026-09-14 (see
 * docs/dev-notes/2026-09-14-debugging-switches-model.md): when it refuses a write on a network the user has
 * not trusted, and when Wi-Fi drops. Treating either as the user's choice would leave recording down after
 * Wi-Fi came back, for a decision nobody made.
 */
enum class WirelessDebuggingOffCause {
    OURS,
    ANDROID_REFUSED,
    ANDROID_NO_WIFI,

    /**
     * The phone left a Wi-Fi network moments ago. AOSP writes the switch off on every disconnect, and when the
     * phone moves straight to another network Wi-Fi already reads connected again (OP9, 2026-10-21).
     */
    ANDROID_NETWORK_CHANGED,

    /**
     * CallVault restarted adbd moments ago, and another app reacted by switching it off. A tester, POCO X7 Pro,
     * 2026-10-22: 1.2-1.5 s after each of our `tcpip:` arms, every time; Shizuku's watchdog is the likely writer.
     */
    AFTER_OUR_ADBD_RESTART,

    /**
     * Wireless debugging went off within [ANDROID_REVERT_WINDOW_MS] of an "on" that anyone made, CallVault or not.
     * Android reverts an on it does not trust 1.2-1.5 s later (POCO, OP9 C99); a person does not switch it on and
     * straight off again.
     */
    ANDROID_REVERTED_AN_ON,

    /**
     * BabApps #463: the phone switched it off within [FirstUnlock.REVERT_WINDOW_MS] of the first unlock of this boot, after an on of OURS in
     * this boot, with no evidence of the user or of another tool. OnePlus (OP9, 2026-11-27) reverts a Wireless debugging restored at boot at
     * the first unlock, 18 s after our restore. Android's doing: the wish is unchanged, and the on is put back by the unlock re-apply rules.
     * Its own window: [ANDROID_REVERT_WINDOW_MS] is not widened for every off.
     */
    OEM_UNLOCK_REVERT,

    /**
     * Samsung Auto Blocker turned it off (BabApps #418): the verdict names it, or its key changed or both switches were forced
     * off together moments ago. Not the user's choice, so the user flag is not set and, when Auto Blocker is turned off,
     * Wireless debugging comes back by the ordinary rules instead of being held off as "turned off by you".
     */
    ANDROID_AUTO_BLOCKER,

    /**
     * The phone is shutting down (ACTION_SHUTDOWN seen, [ShutdownWindow]): some phones write the switch off then (BabApps #408).
     * Android's doing; held as the user's it would stop the recorder from coming back after the reboot.
     */
    ANDROID_SHUTDOWN,

    /** An "off" arrived while the last value seen was already off: the "on" between them was never delivered. */
    OFF_WHILE_ALREADY_OFF,

    /**
     * Another tool switched it (Shizuku, a PC over adb): an ADB TLS connect that is not ours, a shell-uid process that is not ours or a
     * Shizuku binder arrived within seconds of the change (BabApps #434). Neither the user's nor ours: it moves nothing and is not undone.
     */
    THIRD_PARTY,

    /** Nothing proves who did it. Never acted on: the user is asked (BabApps #434). */
    UNKNOWN,

    /** The screen was on and unlocked with Settings or the notification shade in front: positive evidence of the user's own tap. */
    USER;

    companion object {
        /**
         * @param wifiJustLost a Wi-Fi network was lost within the last few seconds.
         * @param weJustRestartedAdbd CallVault opened `tcpip:` or `usb:` within the last few seconds.
         * @param msSinceLastOn how long ago the last "on" of the switch was seen, by anyone; null if none was.
         * @param lastSeenOn the value the observer saw last (null if it has seen none yet).
         */
        fun of(
            weJustTurnedItOff: Boolean,
            weJustTurnedItOn: Boolean,
            wifi: WifiState,
            wifiJustLost: Boolean = false,
            weJustRestartedAdbd: Boolean = false,
            msSinceLastOn: Long? = null,
            lastSeenOn: Boolean? = null,
            autoBlockerOff: Boolean = false,
            duringShutdown: Boolean = false,
            /** The recorder saw the access point change, or the system logged a network change (a mesh roam): Android's. */
            networkEvidence: Boolean = false,
            thirdPartyEvidence: Boolean = false,
            /** Positive evidence of the user: screen on, unlocked, Settings or the shade in front. Without it an unexplained off is [UNKNOWN]. */
            userEvidence: Boolean = false,
            /** The probe POSITIVELY said the user was not at Settings. A third party needs this; an unanswered probe is not it (unknown is asked about). */
            userKnownAbsent: Boolean = false,
            /** The ON this off follows was OURS (a ledger change by us): only then is a quick off a revert by Android. Another's ON followed by an off proves nothing. */
            lastOnWasOurs: Boolean = false,
            /** The off came within [FirstUnlock.REVERT_WINDOW_MS] of the first unlock of this boot, and the ON before it was ours in this boot (#463). */
            nearFirstUnlock: Boolean = false,
        ): WirelessDebuggingOffCause = when {
            weJustTurnedItOff -> OURS
            weJustTurnedItOn -> ANDROID_REFUSED
            duringShutdown -> ANDROID_SHUTDOWN
            autoBlockerOff -> ANDROID_AUTO_BLOCKER
            wifi == WifiState.NOT_CONNECTED -> ANDROID_NO_WIFI
            wifiJustLost || networkEvidence -> ANDROID_NETWORK_CHANGED
            weJustRestartedAdbd -> AFTER_OUR_ADBD_RESTART
            msSinceLastOn != null && msSinceLastOn in 0 until ANDROID_REVERT_WINDOW_MS && lastOnWasOurs -> ANDROID_REVERTED_AN_ON
            // #463: only with no evidence of the user or of another tool (a person at Settings, or a tool, is asked about / theirs).
            nearFirstUnlock && lastOnWasOurs && !userEvidence && !thirdPartyEvidence -> OEM_UNLOCK_REVERT
            // An on-off pair whose on was coalesced away hides a real tap just as well as a phantom: only the probe's positive "nobody at
            // Settings" settles it as a phantom; an unanswered or a positive probe is asked about, so the user's explicit off is kept (R4-3).
            lastSeenOn == false -> if (userKnownAbsent) OFF_WHILE_ALREADY_OFF else UNKNOWN
            // Both a tool and a person in front of Settings: nothing says which, so it is asked about.
            thirdPartyEvidence && userEvidence -> UNKNOWN
            thirdPartyEvidence && userKnownAbsent -> THIRD_PARTY
            userEvidence -> USER
            else -> UNKNOWN
        }

        /** About twice the measured reverts (1.2-1.5 s on the POCO and the OP9). */
        const val ANDROID_REVERT_WINDOW_MS = 3_000L
    }
}
