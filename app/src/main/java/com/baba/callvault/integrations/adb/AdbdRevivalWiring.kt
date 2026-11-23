/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.data.PrivilegedMode

/** What a Shizuku probe saw: whether a server answers, and which one (uid/version) for the always-on log. */
data class ShizukuProbe(val answers: Boolean, val identity: String)

/** Every read [AdbShell] takes before one revival decision, so the wiring from reads to policy is testable without a phone. */
data class RevivalReads(
    val adbdRaw: String,
    val usbOn: Boolean,
    val usbSource: String,
    val wirelessDebuggingOn: Boolean,
    val wifi: WifiState,
    val hasGrant: Boolean,
    val callerMayEnable: Boolean,
    val userTurnedWirelessDebuggingOff: Boolean,
    val shizuku: ShizukuProbe,
    val mode: PrivilegedMode,
    val streak: AdbdStoppedStreak,
)

/** The decision, the line that explains it, and whether a server that answered was overruled (a cycle may then cost it). */
data class RevivalVerdict(
    val decision: AdbdRevivalDecision,
    val inputs: String,
    val shizukuVetoOverruled: Boolean,
)

object AdbdRevivalWiring {
    fun decide(reads: RevivalReads): RevivalVerdict {
        val mayEnable = reads.callerMayEnable && !reads.userTurnedWirelessDebuggingOff
        val decision = AdbdRevivalPolicy.decideWithReason(
            adbd = AdbdState.of(reads.adbdRaw),
            usbDebuggingOn = reads.usbOn,
            wirelessDebuggingOn = reads.wirelessDebuggingOn,
            wifi = reads.wifi,
            hasGrant = reads.hasGrant,
            mayEnable = mayEnable,
            shizukuServerRunning = reads.shizuku.answers,
            stoppedStreak = reads.streak,
            shizukuIsRecorderHost = reads.mode == PrivilegedMode.SHIZUKU,
        )
        val inputs = "reason=\"${decision.reason.text}\"; adbd=${AdbdState.of(reads.adbdRaw)} (init.svc.adbd=${reads.adbdRaw}), " +
            "usbOn=${reads.usbOn} (${reads.usbSource}), wd=${reads.wirelessDebuggingOn}, wifi=${reads.wifi}, grant=${reads.hasGrant}, " +
            "mayEnable=$mayEnable (callerMayEnable=${reads.callerMayEnable}, userOff=${reads.userTurnedWirelessDebuggingOff}), " +
            "mode=${reads.mode}, shizukuRunning=${reads.shizuku.answers} (${reads.shizuku.identity}), " +
            "stoppedChecks=${reads.streak.checks}, stoppedFor=${reads.streak.stoppedForMs}ms"
        // Overruled = a server answers, the mode is standalone and the policy went on to act (not the veto's own reason,
        // not a reason that is itself a NOTHING for another cause): a cycle may then cost that server.
        val overruled = reads.shizuku.answers && reads.mode != PrivilegedMode.SHIZUKU &&
            decision.revival == AdbdRevival.CYCLE_WIRELESS_DEBUGGING
        return RevivalVerdict(decision, inputs, shizukuVetoOverruled = overruled)
    }
}
