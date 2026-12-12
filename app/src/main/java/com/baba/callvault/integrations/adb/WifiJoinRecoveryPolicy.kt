/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * Whether to toggle Wireless debugging (adb_wifi_enabled 0 → 1) after the phone joins a Wi-Fi while the recorder
 * is down (BabApps item 143).
 *
 * After a restart away from Wi-Fi nothing can start the recorder; once Wi-Fi joins, Wireless debugging may still
 * publish no connect service on that network (a Pixel 8 on Android 17 stayed that way for three hours on Wi-Fi).
 * Writing the switch again makes Android re-evaluate the network — and show its own "Allow wireless debugging on
 * this network?" prompt if it does not trust it. At most once per join, never against the user's choice, and
 * every outcome has a name here so the caller can write it to the journal. Free of Android types.
 */
class WifiJoinRecoveryPolicy {
    enum class Decision(val reason: String) {
        TOGGLE("toggling Wireless debugging once for this join"),
        RECORDER_UP("the recorder is up"),
        SUPERSEDED("a newer Wi-Fi join took over"),
        WIFI_GONE("Wi-Fi is no longer connected"),
        USER_TURNED_OFF("the user turned Wireless debugging off"),
        WD_OFF("Wireless debugging reads off"),
        NO_GRANT("no WRITE_SECURE_SETTINGS grant"),
        LOOPBACK_ARMED("the off-Wi-Fi listener is armed, so the keep-alive does not need Wireless debugging"),
        ALREADY_TRIED("already toggled for this join"),
        NOT_ADB_MODE("the privileged mode is not the built-in one (Shizuku carries its own recorder)"),
        CALL_IN_PROGRESS("a call is in progress"),
        REFUSAL_STANDS("Android refused Wireless debugging on this network and nothing has changed since"),
        NO_JOIN("no Wi-Fi join since the service started (the callback for a network that was already connected does not count)"),
        CAUSE_NOT_NO_SERVICE("the relaunch did not end with 'no connect service', so a toggle cannot be the fix"),
        WD_UNREADABLE("Wireless debugging unreadable (Android hides it); toggle not used"),
        NEVER_TURN_OFF("'Never turn Wireless debugging off' is on"),
    }

    private var currentJoin = 0L
    private var toggledJoin = -1L

    /** The id of the latest join, 0 when none was seen; a relaunch notes it when it starts and asks [decide] with it when it ends. */
    @Synchronized
    fun current(): Long = currentJoin

    /** A new Wi-Fi join was seen; the returned id names it. Older joins are superseded. */
    @Synchronized
    fun onJoin(): Long = ++currentJoin

    @Synchronized
    fun decide(
        join: Long,
        recorderAlive: Boolean,
        wifiConnected: Boolean,
        wirelessDebuggingOn: Boolean,
        wirelessDebuggingOffByUser: Boolean,
        hasGrant: Boolean,
        loopbackArmed: Boolean,
        adbMode: Boolean = true,
        callInProgress: Boolean = false,
        refusalStands: Boolean = false,
        relaunchEndedNoService: Boolean = true,
        neverTurnOff: Boolean = false,
        wirelessDebuggingReadable: Boolean = true,
    ): Decision = when {
        join <= 0L -> Decision.NO_JOIN
        recorderAlive -> Decision.RECORDER_UP
        join != currentJoin -> Decision.SUPERSEDED
        // The mode and the call are asked again here, not only when the join was seen: this runs a grace period later
        // (the relaunch rules of 2.5.2: only undo switches we set, never cycle during a call, one recorder host).
        !adbMode -> Decision.NOT_ADB_MODE
        !wifiConnected -> Decision.WIFI_GONE
        wirelessDebuggingOffByUser -> Decision.USER_TURNED_OFF
        !wirelessDebuggingReadable -> Decision.WD_UNREADABLE
        !wirelessDebuggingOn -> Decision.WD_OFF
        !hasGrant -> Decision.NO_GRANT
        loopbackArmed -> Decision.LOOPBACK_ARMED
        neverTurnOff -> Decision.NEVER_TURN_OFF
        !relaunchEndedNoService -> Decision.CAUSE_NOT_NO_SERVICE
        callInProgress -> Decision.CALL_IN_PROGRESS
        // Android refused Wireless debugging here and nothing has changed since: writing the switch again is exactly what
        // the typed refusal forbids until the network changes or the user switches it on (audit #14).
        refusalStands -> Decision.REFUSAL_STANDS
        toggledJoin == join -> Decision.ALREADY_TRIED
        else -> Decision.TOGGLE
    }

    /** The toggle for [join] has been made (or tried): a second one for the same join is refused. */
    @Synchronized
    fun markToggled(join: Long) {
        toggledJoin = join
    }

    companion object {
        /** The toggle follows a relaunch that FAILED; a timed-out one may still be connecting in its worker (review R2). */
        fun mayToggleAfterLaunch(failed: Boolean, timedOut: Boolean): Boolean = failed && !timedOut

        /** The one instance for the process. */
        val shared = WifiJoinRecoveryPolicy()
    }
}
