/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * The decisions of "Wireless debugging only during calls" (BabApps #124, design W1-G04 §7). Pure: the caller reads every input right
 * before it acts, and an input it could not read is passed as unknown, which never reads as permission to switch anything.
 *
 * Owner rules held here: never switch Wireless debugging on against the user ([ArmBlock.WISH_OFF], [ArmBlock.ASKING]); only undo
 * what we switched on (the release keeps the ledger's owner check in [AdbShell.releaseWirelessDebugging]); nothing is written during a
 * call except the arming itself.
 */
object DuringCallsWdPolicy {
    /** After the call ends, with no new call, the release runs (§7.4). */
    const val RELEASE_IDLE_MS = 30_000L

    /** How long after the trust probe's write the read-back waits (§7.3: "read it back after 1.5 s"). */
    const val PROBE_READBACK_MS = 1_500L

    /** The trusted networks remembered (hash only), oldest dropped first. */
    const val MAX_TRUSTED = 24

    /** A refused network is asked again at a new join only after this long, so Android's prompt is not shown on every join (§7.3). */
    const val REPROBE_REFUSED_MS = 6L * 60 * 60 * 1000

    /**
     * The user is back in the app (the "allow this Wi-Fi" notice opens it): a refused network is asked again after this short time, so the
     * user who did what the notice said is not left for hours. Long enough that the prompt Android itself shows has been answered.
     */
    const val REPROBE_AFTER_RETURN_MS = 2L * 60 * 1000

    /** The age a refusal must have before the network is asked again: short after the user came back, long for an ordinary join or tick. */
    fun reprobeAgeMs(afterReturn: Boolean): Long = if (afterReturn) REPROBE_AFTER_RETURN_MS else REPROBE_REFUSED_MS

    /** The window after a ring (or a dial) in which CallVault's own switch-on for that call is allowed. */
    const val ARM_WINDOW_MS = 120_000L

    /** Whether the choice can be made on this phone, and why not. */
    sealed class Availability {
        object Available : Availability()
        data class Unavailable(val reason: Reason) : Availability()
    }

    enum class Reason {
        /** Shizuku mode: the switches are not ours there. */
        NOT_BUILT_IN,

        /** BabApps #407: this build refuses the app's own write of Wireless debugging (a learned refusal for this fingerprint). */
        WRITER_BLOCKED,
    }

    fun choiceAvailability(builtIn: Boolean, writeState: AppWriteState): Availability = when {
        !builtIn -> Availability.Unavailable(Reason.NOT_BUILT_IN)
        writeState == AppWriteState.BLOCKED -> Availability.Unavailable(Reason.WRITER_BLOCKED)
        else -> Availability.Available
    }

    /** What is known of the Wi-Fi network the phone is on, by its identity hash. */
    enum class Trust { TRUSTED, REFUSED, NEVER_PROBED }

    /** Why the arming at a ring must not run (first match wins); null means arm. */
    enum class ArmBlock {
        NOT_THIS_MODE,
        WISH_OFF,
        ASKING,
        AUTO_BLOCKER,
        WRITER_BLOCKED,
        NO_WIFI,
        WIFI_UNKNOWN,
        NETWORK_REFUSED,
        NETWORK_NOT_PROBED,
    }

    data class ArmInputs(
        val modeActive: Boolean,
        val wish: UserWdWish,
        val autoBlocked: Boolean,
        val writeState: AppWriteState,
        val wifi: WifiState,
        val trust: Trust,
        val wdNow: WdState,
    )

    /**
     * A switch that already reads on needs no write and no network judgement: it is the user's or already ours, and Android has accepted
     * this network for it. Everything else needs a Wi-Fi that was probed and accepted (prevention: a call never meets Android's prompt).
     */
    fun armBlock(i: ArmInputs): ArmBlock? = when {
        !i.modeActive -> ArmBlock.NOT_THIS_MODE
        i.wish == UserWdWish.WANTS_OFF -> ArmBlock.WISH_OFF
        i.wish == UserWdWish.ASKING -> ArmBlock.ASKING
        i.autoBlocked -> ArmBlock.AUTO_BLOCKER
        i.wdNow == WdState.ON -> null
        i.writeState == AppWriteState.BLOCKED -> ArmBlock.WRITER_BLOCKED
        i.wifi == WifiState.NOT_CONNECTED -> ArmBlock.NO_WIFI
        i.wifi == WifiState.UNKNOWN -> ArmBlock.WIFI_UNKNOWN
        i.trust == Trust.REFUSED -> ArmBlock.NETWORK_REFUSED
        i.trust == Trust.NEVER_PROBED -> ArmBlock.NETWORK_NOT_PROBED
        else -> null
    }

    /** What the keep-alive's relaunch does in this mode. */
    enum class Relaunch { NOT_THIS_MODE, STAND_DOWN, PROCEED }

    /**
     * §7.4: between calls "recorder down" is normal, so no relaunch, forced or not (a death after our release must not switch the
     * switch back on). During a call, while one is ringing, or while a ring, dial or app-call sign has the arm window open, the ordinary relaunch proceeds. An unreadable call state stands down:
     * the next ring arms.
     */
    fun relaunch(modeActive: Boolean, callUp: Boolean?, armWindowOpen: Boolean = false): Relaunch = when {
        !modeActive -> Relaunch.NOT_THIS_MODE
        callUp == true -> Relaunch.PROCEED
        // A dial (before OFFHOOK) or an app call's ring (telephony idle, audio normal) has no call up yet, yet it just switched Wireless
        // debugging on for this call: the recorder has to start with it, or the arming is half done.
        armWindowOpen -> Relaunch.PROCEED
        else -> Relaunch.STAND_DOWN
    }

    /** Why the release after a call is held back now; null means release. */
    enum class ReleaseHold { NOT_THIS_MODE, CALL_UP, CALL_UNKNOWN, RECORDING, RECORDING_UNKNOWN, TOO_SOON, NOT_WAITING }

    fun releaseHold(
        modeActive: Boolean,
        /** A call end was noted and not yet released. */
        waiting: Boolean,
        callUp: Boolean?,
        recorderRecording: Boolean?,
        idleMs: Long,
    ): ReleaseHold? = when {
        !modeActive -> ReleaseHold.NOT_THIS_MODE
        !waiting -> ReleaseHold.NOT_WAITING
        callUp == null -> ReleaseHold.CALL_UNKNOWN
        callUp -> ReleaseHold.CALL_UP
        recorderRecording == null -> ReleaseHold.RECORDING_UNKNOWN
        recorderRecording -> ReleaseHold.RECORDING
        idleMs < RELEASE_IDLE_MS -> ReleaseHold.TOO_SOON
        else -> null
    }

    /** Why the trust probe does not run now; null means run it. */
    enum class ProbeSkip { NOT_THIS_MODE, CALL_UP, CALL_UNKNOWN, NO_WIFI, ALREADY_JUDGED, REFUSED_RECENTLY, WD_ALREADY_ON, WISH_OFF, ASKING, AUTO_BLOCKER, WRITER_BLOCKED }

    fun probeSkip(
        modeActive: Boolean,
        callUp: Boolean?,
        wifi: WifiState,
        trust: Trust,
        wdNow: WdState,
        wish: UserWdWish,
        autoBlocked: Boolean,
        writeState: AppWriteState,
        /** A refused network was last refused longer ago than [REPROBE_REFUSED_MS]. */
        refusedReprobeDue: Boolean = false,
    ): ProbeSkip? = when {
        !modeActive -> ProbeSkip.NOT_THIS_MODE
        callUp == null -> ProbeSkip.CALL_UNKNOWN
        callUp -> ProbeSkip.CALL_UP
        wifi != WifiState.CONNECTED -> ProbeSkip.NO_WIFI
        trust == Trust.TRUSTED -> ProbeSkip.ALREADY_JUDGED
        trust == Trust.REFUSED && !refusedReprobeDue -> ProbeSkip.REFUSED_RECENTLY
        // On already: the user's (or ours) and no proof about this network, so no judgement and no write.
        wdNow != WdState.OFF -> ProbeSkip.WD_ALREADY_ON
        wish == UserWdWish.WANTS_OFF -> ProbeSkip.WISH_OFF
        wish == UserWdWish.ASKING -> ProbeSkip.ASKING
        autoBlocked -> ProbeSkip.AUTO_BLOCKER
        writeState == AppWriteState.BLOCKED -> ProbeSkip.WRITER_BLOCKED
        else -> null
    }

    /** What the read-back after the probe's write says about the network. */
    enum class ProbeVerdict { TRUSTED, REFUSED, UNKNOWN }

    /** On is accepted; a plain off is Android's refusal; anything unreadable is no verdict (the network stays never-probed and is asked again). */
    fun probeVerdict(readBack: WdState): ProbeVerdict = when (readBack) {
        WdState.ON -> ProbeVerdict.TRUSTED
        WdState.OFF -> ProbeVerdict.REFUSED
        else -> ProbeVerdict.UNKNOWN
    }
}
