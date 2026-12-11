/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * The closed words of the transport lines (BabApps #484 F0c): each reading the timeline and the USB-off snapshot keep as text
 * is looked up here, and anything outside the list reads `<other>`, so no caller text reaches a line.
 */
internal object AdbWords {

    fun word(t: AdbLines): Arg = Arg.line(SafeLine.of(t))

    /** Our own text that is on no closed list: never printed, only its salted key (to tell two apart) and its length. */
    fun unlisted(text: String): Arg = Arg.line(SafeLine.of(AdbLines.WORD_UNLISTED, Arg.key(text), Arg.count(text.length)))

    private const val SZ_ID_UNREADABLE_LEAD = "identity unreadable: "

    fun onOff(b: Boolean): Arg = word(if (b) AdbLines.WORD_ON else AdbLines.WORD_OFF)

    /** `on` / `off`, or `?` for an unknown screen. */
    fun screen(text: String): Arg =
        word(
            when (text) {
                "on" -> AdbLines.WORD_ON
                "off" -> AdbLines.WORD_OFF
                else -> AdbLines.WORD_QUESTION
            },
        )

    /** The shell read of USB debugging as UsbDebuggingShellRead.describe prints it. */
    fun shellRead(text: String): Arg = word(
        when (text) {
            "on" -> AdbLines.WORD_ON
            "off" -> AdbLines.WORD_OFF
            "on(r1)" -> AdbLines.SHELL_ON_R1
            "skip" -> AdbLines.SHELL_SKIP
            "?" -> AdbLines.WORD_QUESTION
            "?(no recorder)" -> AdbLines.SHELL_NO_RECORDER
            "?(failed)" -> AdbLines.SHELL_FAILED
            "?(switch changed)" -> AdbLines.SHELL_SWITCH_CHANGED
            "?(dropped: switch changed mid-read)" -> AdbLines.SHELL_DROPPED
            "?(stale)" -> AdbLines.SHELL_STALE
            else -> AdbLines.WORD_OTHER
        },
    )

    /** A constant of [E] by name (`ON`, `CONNECTED`), else `<other>`. */
    inline fun <reified E : Enum<E>> named(text: String): Arg =
        enumValues<E>().firstOrNull { it.name == text }?.let { Arg.code(it) } ?: word(AdbLines.WORD_OTHER)

    /** `absent`, or the setting's number. */
    fun chargingAdb(text: String): Arg =
        if (text == "absent") word(AdbLines.WORD_ABSENT) else text.toIntOrNull()?.let { Arg.status(it) } ?: word(AdbLines.WORD_OTHER)

    /** The USB_STATE broadcast's flags and gadget functions, comma separated (`connected,configured,mtp,adb`), `?` when unknown, and empty when the state is empty. */
    fun usbState(text: String): Arg {
        if (text.isEmpty()) return word(AdbLines.WORD_EMPTY)
        if (text == "?") return word(AdbLines.WORD_QUESTION)
        return Arg.list(
            text.split(',').map {
                when (it) {
                    "connected" -> word(AdbLines.USB_STATE_CONNECTED)
                    "configured" -> word(AdbLines.USB_STATE_CONFIGURED)
                    "host_connected" -> word(AdbLines.USB_STATE_HOST_CONNECTED)
                    "unlocked" -> word(AdbLines.USB_STATE_UNLOCKED)
                    else -> Arg.usbFunctions(it)
                }
            },
            ListSep.COMMA_TIGHT,
        )
    }

    fun power(text: String): Arg = word(
        when (text) {
            "battery" -> AdbLines.USB_POWER_BATTERY
            "ac" -> AdbLines.USB_POWER_AC
            "usb" -> AdbLines.USB_POWER_USB
            "wireless" -> AdbLines.USB_POWER_WIRELESS
            "?" -> AdbLines.WORD_QUESTION
            else -> AdbLines.WORD_OTHER
        },
    )

    /** An Auto Blocker verdict as its report words (the `text` of [AutoBlockerVerdict]); a new verdict does not compile until it has its word. */
    fun verdict(v: AutoBlockerVerdict): Arg = word(
        when (v) {
            AutoBlockerVerdict.CONFIRMED -> AdbLines.AB_VERDICT_CONFIRMED
            AutoBlockerVerdict.PAIRED_OFF -> AdbLines.AB_VERDICT_PAIRED_OFF
            AutoBlockerVerdict.INFERRED -> AdbLines.AB_VERDICT_INFERRED
            AutoBlockerVerdict.ARMED_WARN -> AdbLines.AB_VERDICT_ARMED_WARN
            AutoBlockerVerdict.NOT_BLOCKING -> AdbLines.AB_VERDICT_NOT_BLOCKING
            AutoBlockerVerdict.NO_SIGNAL -> AdbLines.AB_VERDICT_NO_SIGNAL
        },
    )

    /** `up` / `down`, the recorder's connection as the notice lines say it. */
    fun upDown(up: Boolean): Arg = word(if (up) AdbLines.WORD_UP else AdbLines.WORD_DOWN_LOWER)

    /** `present` / `absent`. */
    fun presence(present: Boolean): Arg = word(if (present) AdbLines.WORD_PRESENT else AdbLines.WORD_ABSENT)

    /** A small integer read, or `unreadable` when there is none (a setting that could not be read). */
    fun readOrUnreadable(v: Int?): Arg = if (v == null) word(AdbLines.WORD_UNREADABLE) else Arg.status(v)

    /** `<n>s ago`, or `none` when it never happened. [ms] is an age in milliseconds. */
    fun agoOrNone(ms: Long?): Arg =
        if (ms == null) word(AdbLines.WORD_NONE) else Arg.line(SafeLine.of(AdbLines.AB_AGO, Arg.seconds(ms / 1000)))

    /** `init.svc.mdnsd` as [AdbShell.mdnsdStateForReport] gives it: the service states, `(unset)` for a ROM without it, `?` when it could not be read. */
    fun mdnsd(text: String): Arg = when (text) {
        "(unset)" -> word(AdbLines.WORD_UNSET)
        "?" -> word(AdbLines.WORD_QUESTION)
        else -> Arg.svcState(text)
    }

    /** An `adb_*` setting's key as the write lines name it: the four we write, else `<other>`. */
    fun settingKey(key: String): Arg = word(
        when (key) {
            AdbSettingsWriter.WD -> AdbLines.ASW_KEY_WD
            AdbSettingsWriter.USB -> AdbLines.ASW_KEY_USB
            KeepPaired.SETTING -> AdbLines.ASW_KEY_LIMIT
            UsbOffSnapshot.CHARGING_ADB -> AdbLines.ASW_KEY_CHARGING
            else -> AdbLines.WORD_OTHER
        },
    )

    /** The value written to [key]: the pairing limit in ms (with its unit, the redactor keeps a measurement), else a small switch value. */
    fun settingValue(key: String, value: String): Arg {
        val n = value.toLongOrNull() ?: return word(AdbLines.WORD_OTHER)
        return if (key == KeepPaired.SETTING) Arg.line(SafeLine.of(AdbLines.KP_MS, Arg.bytes(n))) else Arg.status(n.coerceIn(-99_999L, 99_999L).toInt())
    }

    /** An [AdbdRevivalReason] as its report sentence (the `text` of the constant); a new reason does not compile until it has its word. */
    fun reason(r: AdbdRevivalReason): Arg = word(
        when (r) {
            AdbdRevivalReason.ADBD_NOT_STOPPED -> AdbLines.RV_REASON_ADBD_NOT_STOPPED
            AdbdRevivalReason.SHIZUKU_SERVER_ANSWERS -> AdbLines.RV_REASON_SHIZUKU_SERVER_ANSWERS
            AdbdRevivalReason.AUTO_BLOCKER -> AdbLines.RV_REASON_AUTO_BLOCKER
            AdbdRevivalReason.USB_ON_WAITING_FOR_INIT -> AdbLines.RV_REASON_USB_ON_WAITING_FOR_INIT
            AdbdRevivalReason.USB_ON_STUCK_CYCLE -> AdbLines.RV_REASON_USB_ON_STUCK_CYCLE
            AdbdRevivalReason.USB_ON_STUCK_WD_OFF -> AdbLines.RV_REASON_USB_ON_STUCK_WD_OFF
            AdbdRevivalReason.USB_ON_STUCK_NOT_OURS -> AdbLines.RV_REASON_USB_ON_STUCK_NOT_OURS
            AdbdRevivalReason.USB_ON_STUCK_WD_OURS_RELEASED -> AdbLines.RV_REASON_USB_ON_STUCK_WD_OURS_RELEASED
            AdbdRevivalReason.USB_ON_STUCK_WD_UNKNOWN -> AdbLines.RV_REASON_USB_ON_STUCK_WD_UNKNOWN
            AdbdRevivalReason.USB_ON_STUCK_WD_UNKNOWN_TRIED -> AdbLines.RV_REASON_USB_ON_STUCK_WD_UNKNOWN_TRIED
            AdbdRevivalReason.USB_ON_STUCK_OFF_WIFI -> AdbLines.RV_REASON_USB_ON_STUCK_OFF_WIFI
            AdbdRevivalReason.NO_WIFI -> AdbLines.RV_REASON_NO_WIFI
            AdbdRevivalReason.NO_GRANT -> AdbLines.RV_REASON_NO_GRANT
            AdbdRevivalReason.WD_ON_CYCLE -> AdbLines.RV_REASON_WD_ON_CYCLE
            AdbdRevivalReason.MAY_NOT_ENABLE -> AdbLines.RV_REASON_MAY_NOT_ENABLE
            AdbdRevivalReason.BOTH_OFF_ENABLE -> AdbLines.RV_REASON_BOTH_OFF_ENABLE
        },
    )

    private val LAUNCH_ATTEMPT = Regex("""launch attempt (\d{1,6}) \(adbd stopped\)""")
    private val EARLY_CHECK = Regex("""early check \((.{1,40})\)""")

    /**
     * Why a revival or a release ran: the callers pass their own fixed sentences, each of which is a word here (the launch attempt carries
     * its number, the early check its trigger). Any other text is told by its salted key and length, never copied.
     */
    fun cause(reason: String): Arg {
        when (reason) {
            "Shizuku stopped" -> return word(AdbLines.RV_CAUSE_SHIZUKU_STOPPED)
            "USB debugging switched off" -> return word(AdbLines.RV_CAUSE_USB_OFF)
            "keep-alive relaunch" -> return word(AdbLines.RV_CAUSE_KEEPALIVE)
            "the post-start work" -> return word(AdbLines.RV_CAUSE_POST_START)
            "the daemon launch" -> return word(AdbLines.RV_CAUSE_DAEMON_LAUNCH)
            "the mode change to Shizuku" -> return word(AdbLines.RV_CAUSE_MODE_CHANGE)
            "the permissions screen" -> return word(AdbLines.RV_CAUSE_PERMISSIONS)
            "restarting Shizuku" -> return word(AdbLines.RV_CAUSE_RESTART_SHIZUKU)
            "the USB-default probe" -> return word(AdbLines.RV_CAUSE_USB_PROBE)
            "disabling offline recording" -> return word(AdbLines.RV_CAUSE_DISABLING_OFFLINE)
            "closing the off-Wi-Fi listener after the call" -> return word(AdbLines.RV_CAUSE_CLOSING_LISTENER)
            "arming the loopback listener" -> return word(AdbLines.RV_CAUSE_ARMING_LOOPBACK)
            "the updater" -> return word(AdbLines.RV_CAUSE_UPDATER)
            "the log collector" -> return word(AdbLines.RV_CAUSE_LOG_COLLECTOR)
            "post-start work" -> return word(AdbLines.RV_CAUSE_POST_START_WORK)
        }
        LAUNCH_ATTEMPT.matchEntire(reason)?.let { return Arg.line(SafeLine.of(AdbLines.RV_CAUSE_LAUNCH_ATTEMPT, Arg.seq(it.groupValues[1].toInt()))) }
        EARLY_CHECK.matchEntire(reason)?.let { m ->
            val trigger = AdbdEarlyCheckTrigger.entries.firstOrNull { it.label == m.groupValues[1] }
            if (trigger != null) {
                return Arg.line(
                    SafeLine.of(
                        AdbLines.RV_CAUSE_EARLY,
                        word(
                            when (trigger) {
                                AdbdEarlyCheckTrigger.SCREEN_ON -> AdbLines.RV_CAUSE_EARLY_SCREEN_ON
                                AdbdEarlyCheckTrigger.WIFI_JOINED -> AdbLines.RV_CAUSE_EARLY_WIFI_JOINED
                                AdbdEarlyCheckTrigger.USB_STATE_CHANGED -> AdbLines.RV_CAUSE_EARLY_USB_STATE
                                AdbdEarlyCheckTrigger.RECORDER_DIED -> AdbLines.RV_CAUSE_EARLY_RECORDER_DIED
                                AdbdEarlyCheckTrigger.RINGING -> AdbLines.RV_CAUSE_EARLY_RINGING
                            },
                        ),
                    ),
                )
            }
        }
        return unlisted(reason)
    }

    private val USB_SOURCE = Regex("""setting=([01]), shellRead=(null|true|false)""")

    /** The revival's `usbSource` text: the setting and the shell's read, as [AdbShell] writes it (other text is told by its salted key and length). */
    fun usbSource(text: String): Arg {
        val m = USB_SOURCE.matchEntire(text) ?: return unlisted(text)
        val shell = when (m.groupValues[2]) {
            "null" -> word(AdbLines.WORD_NULL)
            else -> Arg.flag(m.groupValues[2] == "true")
        }
        return Arg.line(SafeLine.of(AdbLines.RV_USB_SOURCE, Arg.status(m.groupValues[1].toInt()), shell))
    }

    /** Where a connect port came from, as [ConnectPortFinder.Source.label] says it. */
    fun source(s: ConnectPortFinder.Source): Arg = word(
        when (s) {
            ConnectPortFinder.Source.LAST_GOOD -> AdbLines.CP_SRC_LAST_GOOD
            ConnectPortFinder.Source.MDNS -> AdbLines.CP_SRC_MDNS
            ConnectPortFinder.Source.SCAN -> AdbLines.CP_SRC_SCAN
        },
    )

    private val SHIZUKU_ID = Regex("""uid=(\d{1,7}) version=(\d{1,7})""")
    private val SHIZUKU_NO_ANSWER = Regex("""identity unreadable: no answer within (\d{1,9})ms""")

    /**
     * What a Shizuku probe says of the server ([ShizukuProbe.identity]): its uid and version, or one of the fixed sentences (no server, the probe
     * failed or is busy, no answer in time). A failure's own words (`identity unreadable: <class>: <message>`, Android's exception message) are shaped as text; any other text is told by its salted key and length.
     */
    fun shizukuIdentity(text: String): Arg {
        SHIZUKU_ID.matchEntire(text)?.let { return Arg.line(SafeLine.of(AdbLines.SZ_ID, Arg.uid(it.groupValues[1].toInt()), Arg.count(it.groupValues[2].toInt()))) }
        SHIZUKU_NO_ANSWER.matchEntire(text)?.let { return Arg.line(SafeLine.of(AdbLines.SZ_ID_NO_ANSWER, Arg.ms(it.groupValues[1].toLong()))) }
        return when (text) {
            "no server" -> word(AdbLines.SZ_ID_NO_SERVER)
            "probe failed" -> word(AdbLines.SZ_ID_PROBE_FAILED)
            "identity read still busy" -> word(AdbLines.SZ_ID_BUSY)
            else -> if (text.startsWith(SZ_ID_UNREADABLE_LEAD)) Arg.skeleton(text) else unlisted(text)
        }
    }

    /** Which read failed, for [AdbShell.logReadFailureOnce]: the four names callers give, anything else is told by its salted key and length. */
    fun readName(what: String): Arg = when (what) {
        "ShizukuBackend.probe" -> word(AdbLines.RD_ZK_PROBE)
        "CallInProgressGate.isCallInProgress" -> word(AdbLines.RD_CALL_GATE)
        "AutoBlockerNotice.evaluate" -> word(AdbLines.RD_AB_NOTICE)
        "observeAdbd" -> word(AdbLines.RD_OBSERVE_ADBD)
        else -> unlisted(what)
    }

    private const val KEYS = "adb_wifi_enabled|adb_enabled|adb_allowed_connection_time|allow_charging_adb"
    private val TRAIL_FOUND_RECORDER = Regex("""the recorder found ($KEYS) already (\d{1,10})""")
    private val TRAIL_ALREADY_READS = Regex("""($KEYS) already reads (\d{1,10})""")
    private val TRAIL_FOUND_SHELL = Regex("""the app shell found ($KEYS) already (\d{1,10})""")
    private val TRAIL_NO_CLEAR_READS = Regex("""the recorder gave no clear answer but the shell reads ($KEYS)=(\d{1,10})""")
    private val TRAIL_NO_CLEAR_BACK = Regex("""the recorder gave no clear answer and nothing could read ($KEYS) back""")

    private val TRAIL_WORDS: Map<String, AdbLines> = mapOf(
        "recorder: failed" to AdbLines.TR_RECORDER_FAILED,
        "recorder: unavailable" to AdbLines.TR_RECORDER_UNAVAILABLE,
        "recorder: refused" to AdbLines.TR_RECORDER_REFUSED,
        "app shell: no" to AdbLines.TR_APP_SHELL_NO,
        "app shell wrote it" to AdbLines.TR_APP_SHELL_WROTE,
        "app write skipped: this build refuses it" to AdbLines.TR_APP_WRITE_SKIPPED,
        "app write worked" to AdbLines.TR_APP_WRITE_WORKED,
        "a call started meanwhile" to AdbLines.TR_CALL_MEANWHILE,
        "a call is in progress" to AdbLines.TR_CALL_IN_PROGRESS,
        "the recorder says a recording is running" to AdbLines.TR_RECORDER_RECORDING,
        "recorder wrote it" to AdbLines.TR_RECORDER_WROTE,
        "the restore plan is only for putting back our own pending switch-off" to AdbLines.TR_RESTORE_ONLY,
        "no Wi-Fi" to AdbLines.TR_NO_WIFI,
        "this build refuses the app's own write" to AdbLines.TR_BUILD_REFUSES,
        "Samsung Auto Blocker is blocking" to AdbLines.TR_AB_BLOCKING,
        "nothing written" to AdbLines.TR_NOTHING_WRITTEN,
    )

    private fun keyed(template: AdbLines, m: MatchResult): Arg =
        Arg.line(SafeLine.of(template, settingKey(m.groupValues[1]), settingValue(m.groupValues[1], m.groupValues[2])))

    /**
     * The `trail` of a [SettingWriteResult], the router's and the writer's own sentences joined by `; `. Each sentence of ours is a word
     * (the setting named by its closed key); a sentence that carries Android's text (`app write refused: <message>`) keeps its lead and
     * shapes the rest as text; anything else is told by its salted key and length, never copied.
     */
    fun trail(trail: String): Arg = Arg.list(trail.split("; ").map { trailSegment(it) }, ListSep.SEMICOLON)

    private fun trailSegment(segment: String): Arg {
        TRAIL_WORDS[segment]?.let { return word(it) }
        TRAIL_FOUND_RECORDER.matchEntire(segment)?.let { return keyed(AdbLines.TR_RECORDER_FOUND, it) }
        TRAIL_ALREADY_READS.matchEntire(segment)?.let { return keyed(AdbLines.TR_ALREADY_READS, it) }
        TRAIL_FOUND_SHELL.matchEntire(segment)?.let { return keyed(AdbLines.TR_APP_SHELL_FOUND, it) }
        TRAIL_NO_CLEAR_READS.matchEntire(segment)?.let { return keyed(AdbLines.TR_NO_CLEAR_READS, it) }
        TRAIL_NO_CLEAR_BACK.matchEntire(segment)?.let { return Arg.line(SafeLine.of(AdbLines.TR_NO_CLEAR_BACK, settingKey(it.groupValues[1]))) }
        for ((lead, template) in listOf(
            "app write refused (not the debugging block): " to AdbLines.TR_APP_REFUSED_OTHER,
            "app write refused: " to AdbLines.TR_APP_REFUSED,
            "app write failed: " to AdbLines.TR_APP_FAILED,
        )) {
            if (segment.startsWith(lead)) return Arg.line(SafeLine.of(template, Arg.skeleton(segment.removePrefix(lead))))
        }
        return if (segment.isEmpty()) word(AdbLines.WORD_EMPTY) else unlisted(segment)
    }
}
