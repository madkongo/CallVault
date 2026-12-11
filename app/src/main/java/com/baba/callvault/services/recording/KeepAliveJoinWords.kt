/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.AdbdEarlyCheckTrigger
import com.baba.callvault.integrations.adb.WifiJoinRecoveryPolicy
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.KeepAliveLines

/*
 * The closed words of the keep-alive's always-on lines (BabApps #484, R3B row 3). Every value a line can carry is an enum of
 * ours or a sealed class of ours, so no free String reaches the always-on file, and a new value does not compile until it has a
 * template. The bytes are the text the lines had as Strings, except `->` for the arrow (the ASCII rule).
 */

/** Why the timeline is looked at: the closed words of `TransportTimeline.snapshot`. */
internal enum class SnapshotWhy(val word: AdbLines) {
    TICK(AdbLines.SNAPSHOT_WHY_TICK),
    SCREEN(AdbLines.SNAPSHOT_WHY_SCREEN),
    DEATH(AdbLines.SNAPSHOT_WHY_DEATH),
    RELAUNCH(AdbLines.SNAPSHOT_WHY_RELAUNCH),
}

/** Why an interrupted Wi-Fi join toggle is put back now. */
internal enum class RecoverWhy(val template: KeepAliveLines) {
    TICK(KeepAliveLines.JW_TICK),
    RELAUNCH(KeepAliveLines.JW_RELAUNCH),
}

/** The last look before the first write of a join toggle found a reason not to write. */
internal enum class ToggleAbort(val template: KeepAliveLines) {
    SERVICE_STOPPING(KeepAliveLines.JA_STOPPING),
    MODE_CHANGED(KeepAliveLines.JA_MODE_CHANGED),
    CALL_IN_PROGRESS(KeepAliveLines.JA_CALL),
    USER_SWITCHED_OFF(KeepAliveLines.JA_USER_OFF),
}

/** Why the "no connect service" retry backoff ended; the early-check form has its own function (it carries the trigger). */
internal enum class BackoffEnd(val template: KeepAliveLines) {
    USB_SWITCH_CHANGED(KeepAliveLines.BO_USB_SWITCH),
    WD_SWITCH_CHANGED(KeepAliveLines.BO_WD_SWITCH),
    WIFI_LOST(KeepAliveLines.BO_WIFI_LOST),
    WIFI_JOINED(KeepAliveLines.BO_WIFI_JOINED),
    RECORDER_CONNECTED(KeepAliveLines.BO_RECORDER_CONNECTED),
}

/** The relaunch steps that re-check the mode first. */
internal enum class AdbStep(val template: KeepAliveLines) {
    REVIVE_ADBD(KeepAliveLines.ST_REVIVE_ADBD),
    REENABLE_WIRELESS_DEBUGGING(KeepAliveLines.ST_REENABLE_WD),
    REBUILD_CONNECTION(KeepAliveLines.ST_REBUILD_ADB),
    DROP_TIMED_OUT_CONNECTION(KeepAliveLines.ST_DROP_TIMED_OUT),
}

/** Which call reconciled the ADB watchers. */
internal enum class WatchWhy(val template: KeepAliveLines) {
    CREATE(KeepAliveLines.WH_CREATE),
    TICK(KeepAliveLines.WH_TICK),
    START_COMMAND(KeepAliveLines.WH_START_COMMAND),
}

/**
 * A relaunch not attempted, written once per reason in a row. A data class, so the dedup compares the typed value: the same
 * reason with the same numbers is one line, a changed number is a new line, exactly as the text compare did.
 */
internal sealed class SkipReason {
    abstract fun line(): SafeLine

    object LocalFallbackBusy : SkipReason() {
        override fun line() = SafeLine.of(KeepAliveLines.SK_LOCAL_FALLBACK)
    }

    object NoWifiOffWifiOff : SkipReason() {
        override fun line() = SafeLine.of(KeepAliveLines.SK_NO_WIFI)
    }

    /** [openPortFailures] is null where the open-port path was not consulted. */
    data class RecoveryImpossible(val known: ReadinessNotice, val openPortFailures: Int? = null) : SkipReason() {
        override fun line() =
            if (openPortFailures == null) SafeLine.of(KeepAliveLines.SK_IMPOSSIBLE, Arg.code(known))
            else SafeLine.of(KeepAliveLines.SK_IMPOSSIBLE_PORT, Arg.code(known), Arg.count(openPortFailures))
    }

    data class BackingOff(val streak: Int) : SkipReason() {
        override fun line() = SafeLine.of(KeepAliveLines.SK_BACKING_OFF, Arg.count(streak))
    }

    object RefusalStands : SkipReason() {
        override fun line() = SafeLine.of(KeepAliveLines.SK_REFUSAL_STANDS)
    }

    /** G04-E (#124): "only during calls" keeps the recorder down between calls on purpose. */
    object ArmedForCalls : SkipReason() {
        override fun line() = SafeLine.of(KeepAliveLines.SK_ARMED_FOR_CALLS)
    }
}

/** Which kind of start a skipped start was. */
internal sealed class Starter {
    abstract fun line(): SafeLine

    object Boot : Starter() {
        override fun line() = SafeLine.of(KeepAliveLines.SS_BOOT)
    }

    data class Retry(val attempt: Int) : Starter() {
        override fun line() = SafeLine.of(KeepAliveLines.SS_RETRY, Arg.count(attempt))
    }

    object Plain : Starter() {
        override fun line() = SafeLine.of(KeepAliveLines.SS_START)
    }
}

internal object KeepAliveJoinWords {
    /** The decision's reason, one template per value (an exhaustive `when`: a new value does not compile until it has its words). */
    fun decision(decision: WifiJoinRecoveryPolicy.Decision): SafeLine = SafeLine.of(
        when (decision) {
            WifiJoinRecoveryPolicy.Decision.TOGGLE -> KeepAliveLines.JD_TOGGLE
            WifiJoinRecoveryPolicy.Decision.RECORDER_UP -> KeepAliveLines.JD_RECORDER_UP
            WifiJoinRecoveryPolicy.Decision.SUPERSEDED -> KeepAliveLines.JD_SUPERSEDED
            WifiJoinRecoveryPolicy.Decision.WIFI_GONE -> KeepAliveLines.JD_WIFI_GONE
            WifiJoinRecoveryPolicy.Decision.USER_TURNED_OFF -> KeepAliveLines.JD_USER_TURNED_OFF
            WifiJoinRecoveryPolicy.Decision.WD_OFF -> KeepAliveLines.JD_WD_OFF
            WifiJoinRecoveryPolicy.Decision.NO_GRANT -> KeepAliveLines.JD_NO_GRANT
            WifiJoinRecoveryPolicy.Decision.LOOPBACK_ARMED -> KeepAliveLines.JD_LOOPBACK_ARMED
            WifiJoinRecoveryPolicy.Decision.ALREADY_TRIED -> KeepAliveLines.JD_ALREADY_TRIED
            WifiJoinRecoveryPolicy.Decision.NOT_ADB_MODE -> KeepAliveLines.JD_NOT_ADB_MODE
            WifiJoinRecoveryPolicy.Decision.CALL_IN_PROGRESS -> KeepAliveLines.JD_CALL_IN_PROGRESS
            WifiJoinRecoveryPolicy.Decision.REFUSAL_STANDS -> KeepAliveLines.JD_REFUSAL_STANDS
            WifiJoinRecoveryPolicy.Decision.NO_JOIN -> KeepAliveLines.JD_NO_JOIN
            WifiJoinRecoveryPolicy.Decision.CAUSE_NOT_NO_SERVICE -> KeepAliveLines.JD_CAUSE_NOT_NO_SERVICE
            WifiJoinRecoveryPolicy.Decision.WD_UNREADABLE -> KeepAliveLines.JD_WD_UNREADABLE
            WifiJoinRecoveryPolicy.Decision.NEVER_TURN_OFF -> KeepAliveLines.JD_NEVER_TURN_OFF
        },
    )

    /** The early check's trigger as the words the line has always used (`label`). */
    fun trigger(trigger: AdbdEarlyCheckTrigger): SafeLine = SafeLine.of(
        when (trigger) {
            AdbdEarlyCheckTrigger.SCREEN_ON -> KeepAliveLines.TRG_SCREEN_ON
            AdbdEarlyCheckTrigger.WIFI_JOINED -> KeepAliveLines.TRG_WIFI_JOINED
            AdbdEarlyCheckTrigger.USB_STATE_CHANGED -> KeepAliveLines.TRG_USB_STATE
            AdbdEarlyCheckTrigger.RECORDER_DIED -> KeepAliveLines.TRG_RECORDER_DIED
            AdbdEarlyCheckTrigger.RINGING -> KeepAliveLines.TRG_RINGING
        },
    )

    /** A nullable read or age as a number, or the word it has always printed for none. */
    fun nullable(value: Int?): Arg = if (value == null) Arg.line(SafeLine.of(KeepAliveLines.WORD_NULL)) else Arg.count(value)

    fun nullableMs(value: Long?): Arg = if (value == null) Arg.line(SafeLine.of(KeepAliveLines.WORD_NULL)) else Arg.ms(value)
}
