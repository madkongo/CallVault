/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * What a Shizuku probe saw: whether a server answers, and which one (uid/version) for the always-on log. [hung]: the server did not answer in
 * time (or an earlier read is still stuck): UNKNOWN, so [answers] stays true (the veto is kept, no "gone" is inferred); only `answers=false`
 * (no server) is a fact.
 */
data class ShizukuProbe(val answers: Boolean, val identity: String, val hung: Boolean = false) {
    /** The server's uid parsed from [identity] (`uid=2000 version=13`); null when the identity was not read or does not carry one (N2-036). */
    val uid: Int? get() = parseUid(identity)

    companion object {
        private val UID = Regex("""(?:^|[^A-Za-z0-9_])uid=(\d+)\b""")
        fun parseUid(identity: String): Int? = UID.find(identity)?.groupValues?.get(1)?.toIntOrNull()
    }
}

/** Every read [AdbShell] takes before one revival decision, so the wiring from reads to policy is testable without a phone. */
data class RevivalReads(
    val adbdRaw: String,
    val usbOn: Boolean,
    val usbSource: String,
    val wirelessDebuggingOn: Boolean,
    /** Nothing could read the switch (a redacted read and no recorder to ask): not the same as off. Carried for the policy and the log. */
    val wdUnknown: Boolean = false,
    val wifi: WifiState,
    val hasGrant: Boolean,
    val callerMayEnable: Boolean,
    val userTurnedWirelessDebuggingOff: Boolean,
    val shizuku: ShizukuProbe,
    val mode: PrivilegedMode,
    val streak: AdbdStoppedStreak,
    /** Samsung Auto Blocker is on (BabApps #418): every switch we write is turned off again. */
    val autoBlocked: Boolean = false,
    /** The ledger's last known change is our own off and the user does not want it off (#391). */
    val wdReleasedByUs: Boolean = false,
    /** The one switch-on for an unreadable switch was already written during this stop (#391/#262). */
    val wdUnknownEnableSpent: Boolean = false,
    /** CallVault's off-Wi-Fi listener is armed (#391 off Wi-Fi). */
    val loopbackArmed: Boolean = false,
)

/** The decision and the line that explains it. */
data class RevivalVerdict(
    val decision: AdbdRevivalDecision,
    val line: SafeLine,
) {
    /** [line] as text. */
    val inputs: String get() = line.render()
}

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
            autoBlocked = reads.autoBlocked,
            extra = RevivalExtras(
                shizukuUid = reads.shizuku.uid,
                wdUnknown = reads.wdUnknown,
                wdUnknownEnableSpent = reads.wdUnknownEnableSpent,
                wdReleasedByUs = reads.wdReleasedByUs,
                loopbackArmed = reads.loopbackArmed,
            ),
        )
        val adbd = AdbdState.of(reads.adbdRaw)
        val inputs = SafeLine.of(
            AdbLines.RV_INPUTS,
            AdbWords.reason(decision.reason), Arg.code(adbd), Arg.svcState(reads.adbdRaw),
            Arg.flag(reads.usbOn), AdbWords.usbSource(reads.usbSource),
            Arg.flag(reads.wirelessDebuggingOn), AdbWords.word(if (reads.wdUnknown) AdbLines.RV_INPUT_WD_UNREADABLE else AdbLines.WORD_EMPTY),
            Arg.code(reads.wifi), Arg.flag(reads.hasGrant),
            Arg.flag(mayEnable), Arg.flag(reads.callerMayEnable), Arg.flag(reads.userTurnedWirelessDebuggingOff),
            Arg.code(reads.mode), Arg.flag(reads.shizuku.answers), AdbWords.shizukuIdentity(reads.shizuku.identity),
            if (reads.shizuku.answers) Arg.line(SafeLine.of(AdbLines.RV_INPUT_VETO, Arg.line(ShizukuVeto.line(reads.shizuku.uid, reads.shizuku.identity)))) else AdbWords.word(AdbLines.WORD_EMPTY),
            Arg.flag(reads.wdReleasedByUs), Arg.flag(reads.wdUnknownEnableSpent), Arg.flag(reads.loopbackArmed),
            Arg.flag(reads.autoBlocked), Arg.count(reads.streak.checks), Arg.ms(reads.streak.stoppedForMs),
        )
        return RevivalVerdict(decision, inputs)
    }
}
