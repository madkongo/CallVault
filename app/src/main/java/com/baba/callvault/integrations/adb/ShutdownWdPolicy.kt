/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** What the shutdown hook did, or why it did nothing. */
enum class ShutdownWdDecision {
    /** Wireless debugging was off and every rule allows CallVault to switch it on: do, so the phone boots with it on. */
    SWITCH_ON,

    /** Shizuku mode: CallVault does not touch Wireless debugging there. */
    SKIP_MODE,

    /** The user switched recording off. */
    SKIP_RECORDING_OFF,

    /** No live recorder to write as the shell. */
    SKIP_NO_RECORDER,

    /** A call is in progress. */
    SKIP_CALL,

    /** The switch could not be read, so nothing is known to be off. */
    SKIP_UNREADABLE,

    /** It is on already: the user's switch or ours, either way left as it is. */
    LEAVE_ALREADY_ON,

    /** The user turned it off, and has not opted into CallVault overriding that. */
    LEAVE_USERS_OFF,

    /** No Wi-Fi: Android would put the switch straight back to 0. */
    LEAVE_NO_WIFI,

    /** The enable gate says no for another reason (no grant). */
    SKIP_NOT_ALLOWED,

    /** The app can write by itself on this phone; nothing is toggled at shutdown there. */
    SKIP_APP_CAN_WRITE,

    /** Wireless debugging is off and nothing proves that it was not the user who turned it off. */
    SKIP_USER_STATE_UNPROVEN,
}

/**
 * What CallVault does with Wireless debugging when the phone shuts down (BabApps #407, owner decision 4).
 *
 * Android 17 QPR3 closes the app's own write, and the recorder (a shell process) dies with the shutdown, so the one
 * moment a shell can still write is now. Wireless debugging survives a reboot (`persist.adb.tls_server.enable`): on with the
 * phone going down means on with it coming up, and the keep-alive can reach adbd again. Pure: every input is passed in, and
 * the decision is the same one the keep-alive would take after boot, made while a shell still exists.
 */
object ShutdownWdPolicy {
    fun decide(
        modeAllows: Boolean,
        recordingOn: Boolean,
        recorderAlive: Boolean,
        callInProgress: Boolean,
        trueWd: Int?,
        gate: WirelessDebuggingEnable,
        appCanWrite: Boolean = false,
        userStateProven: Boolean = true,
    ): ShutdownWdDecision = when {
        !modeAllows -> ShutdownWdDecision.SKIP_MODE
        !recordingOn -> ShutdownWdDecision.SKIP_RECORDING_OFF
        !recorderAlive -> ShutdownWdDecision.SKIP_NO_RECORDER
        callInProgress -> ShutdownWdDecision.SKIP_CALL
        appCanWrite -> ShutdownWdDecision.SKIP_APP_CAN_WRITE
        trueWd == null -> ShutdownWdDecision.SKIP_UNREADABLE
        else -> when (gate) {
            WirelessDebuggingEnable.ALREADY_ON -> ShutdownWdDecision.LEAVE_ALREADY_ON
            WirelessDebuggingEnable.RESPECT_USER -> ShutdownWdDecision.LEAVE_USERS_OFF
            WirelessDebuggingEnable.NO_WIFI -> ShutdownWdDecision.LEAVE_NO_WIFI
            WirelessDebuggingEnable.NO_GRANT -> ShutdownWdDecision.SKIP_NOT_ALLOWED
            // G04-E: "only during calls" keeps it off between calls, a shutdown included.
            WirelessDebuggingEnable.DURING_CALLS_IDLE -> ShutdownWdDecision.SKIP_MODE
            // An off nobody has accounted for may be the user's; the read that would say so was hidden.
            WirelessDebuggingEnable.WRITE ->
                if (userStateProven) ShutdownWdDecision.SWITCH_ON else ShutdownWdDecision.SKIP_USER_STATE_UNPROVEN
        }
    }
}
