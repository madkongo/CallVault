/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.media.AudioManager
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.SwitchCode
import com.baba.callvault.server.TelecomProp
import com.baba.callvault.server.WifiCallingFacts
import com.baba.callvault.server.WifiTransport
import com.baba.callvault.server.WifiWhy
import com.baba.callvault.services.recording.callswitch.CallSwitchLog
import com.baba.callvault.services.recording.callswitch.MixAnswer
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallSwitchLines

/**
 * One carrier call's Wi-Fi proof (BabApps #695): whether Telecom lists the call as a Wi-Fi call, read by the recorder. It is asked on a Samsung call that
 * 2.5.1's own path cannot switch. Used on `cv-route` only; a new one per call.
 *
 * At most [MAX_READS] reads per call, at most one per [RETRY_GAP_MS], which covers the whole switch window; a WIFI answer is kept for the call, but proves
 * nothing once the window is over, also when the read began inside it. One more read, for the log only, is made by [logLate]. Every read says its answer in the always-on log,
 * UNKNOWN with its reason included. UNKNOWN never proves anything. A read that found the slot busy is not counted (review r1 M4): nothing was read.
 * The transport is read only on a Samsung while the call is IN_COMMUNICATION; any other call says why it was not read, with no read at all (review r1 cost).
 * Its methods are synchronized: the route loop reads it, and a report or a new call may look at it from another thread (review r1 M5).
 */
internal class WifiCallProof(
    private val read: () -> String? = ::askRecorder,
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val log: (SafeLine) -> Unit = {},
    private val sinceStart: () -> Long = { 0L },
) {
    data class Read(val transport: WifiTransport, val why: WifiWhy, val props: List<TelecomProp> = emptyList())

    /** Why a call's transport was not read at all; [NO_ROUTE_READ] stands for a value the new route has not read. */
    enum class NotRead { NOT_SAMSUNG, NOT_IN_COMMUNICATION, NO_ROUTE_READ }

    @Volatile var last: Read = Read(WifiTransport.UNKNOWN, WifiWhy.NOT_READ)
        private set
    @Volatile var reads = 0
        private set
    private var lastAtMs: Long? = null
    private var transportTold = false
    private var lateReadTried = false
    private var lastDecision: WifiCallRoute.Decision? = null
    private var lastMixRefusal: SwitchCode? = null
    private var mixRefusalTold = false
    private var decisionLines = 0
    private var leftTold = false

    /**
     * True only on a WIFI answer that is there while the switch window is still open: a read may take [ASK_CAP_MS], so the time is asked again after it.
     * Reads again when allowed; never more than [MAX_READS] times in the call.
     */
    @Synchronized
    fun proven(): Boolean {
        if (last.transport != WifiTransport.WIFI) readIfDue()
        return last.transport == WifiTransport.WIFI && sinceStart() <= WifiCallRoute.SWITCH_WINDOW_MS
    }

    /**
     * The per-call line, [LOG_READ_AFTER_MS] into the capture, once: a read on a Samsung that is IN_COMMUNICATION and was not read yet; otherwise one
     * `not read` line with no read (another maker, or a VoLTE call in IN_CALL, costs no `dumpsys`). [isSamsung] and [inCommunication] are asked only then.
     */
    @Synchronized
    fun logOnce(msSinceCaptureStart: Long, isSamsung: () -> Boolean, inCommunication: () -> Boolean) {
        if (transportTold || msSinceCaptureStart < LOG_READ_AFTER_MS) return
        if (reads > 0) { transportTold = true; return }
        val why = if (!isSamsung()) NotRead.NOT_SAMSUNG else if (!inCommunication()) NotRead.NOT_IN_COMMUNICATION else null
        if (why != null) {
            transportTold = true
            log(SafeLine.of(CallSwitchLines.WIFI_TRANSPORT_NOT_READ, Arg.code(why)))
            return
        }
        val before = lastAtMs
        readIfDue()
        // Told once a read was made and logged, even a busy one (review r2): a recorder busy all call must not log a line every second.
        if (lastAtMs != before) transportTold = true
    }

    /**
     * One read for the log only, [LATE_READ_AFTER_MS] into the capture, for a call still unproven: it tells a property that was never set from one set late.
     * Tried once, and only on a Samsung carrier call that is IN_COMMUNICATION. Its answer is never kept, so [proven] cannot see it.
     */
    @Synchronized
    fun logLate(msSinceCaptureStart: Long, isSamsung: () -> Boolean, inCommunication: () -> Boolean, carrierCall: () -> Boolean) {
        if (lateReadTried || msSinceCaptureStart < LATE_READ_AFTER_MS) return
        lateReadTried = true
        if (last.transport == WifiTransport.WIFI || !isSamsung() || !inCommunication() || !carrierCall()) return
        readAndSay(reads + 1)
    }

    /** The check at the call's start, said once per start and outside the cap below: what it read and what it decided. */
    fun noteStart(d: WifiCallRoute.Decision, i: WifiCallRoute.Inputs) = log(routeLine(d, i, atStart = true))

    /** The shipped route's decision and what led to it, said when the decision changes, at most [MAX_DECISION_LINES] times in the call: the reason a call switched or stayed. */
    @Synchronized
    fun noteDecision(d: WifiCallRoute.Decision, i: WifiCallRoute.Inputs) {
        if (d == lastDecision || decisionLines >= MAX_DECISION_LINES) return
        lastDecision = d
        decisionLines++
        log(routeLine(d, i, atStart = false))
    }

    /**
     * A proof-switched call opens the app-call mix only when the recorder's own check of it answered READY this tick (review r1 M1): NOT_ARMED,
     * TOO_LATE, another capture, no answer, anything else stays, said once per answer and within the call's line cap.
     */
    @Synchronized
    fun mixReady(check: SwitchCode?): Boolean {
        if (check == SwitchCode.READY) return true
        if ((!mixRefusalTold || check != lastMixRefusal) && decisionLines < MAX_DECISION_LINES) {
            mixRefusalTold = true
            lastMixRefusal = check
            decisionLines++
            log(SafeLine.of(CallSwitchLines.WIFI_MIX_NOT_READY, Arg.code(check ?: MixAnswer.UNKNOWN)))
        }
        return false
    }

    /**
     * A call proven to be a Wi-Fi call that the shipped route leaves to the new one, once per call (BabApps #701): without it the report shows the proof and a
     * decision to switch, and then nothing. What the new route last read goes with it; it may have switched already.
     */
    @Synchronized
    fun noteLeftToOther(inputs: com.baba.callvault.services.recording.callswitch.RouteInputs?) {
        if (leftTold) return
        leftTold = true
        log(SafeLine.of(CallSwitchLines.PROOF_LEFT_TO_OTHER, Arg.code(inputs?.mix ?: MixAnswer.UNKNOWN), Arg.code(inputs?.near ?: NotRead.NO_ROUTE_READ), Arg.code(inputs?.recorderFar ?: NotRead.NO_ROUTE_READ)))
    }

    private fun readIfDue() {
        if (reads >= MAX_READS) return
        val now = clock()
        lastAtMs?.let { if (now - it < RETRY_GAP_MS) return }
        reads++
        lastAtMs = now
        val r = readAndSay(reads)
        last = r
        if (r.why in NOT_A_READ) reads-- // a busy slot read nothing: it is not one of the call's reads (the gap still applies)
    }

    /** One read and its line; `at` is when the answer was there. */
    private fun readAndSay(readNumber: Int): Read {
        val r = runCatching(read).fold({ parse(it) }, { Read(WifiTransport.UNKNOWN, WifiWhy.READ_THREW) })
        log(line(r, readNumber, sinceStart()))
        if (r.props.isNotEmpty()) log(SafeLine.of(CallSwitchLines.WIFI_PROPS, Arg.list(r.props.map { Arg.code(it) }, ListSep.COMMA_TIGHT)))
        return r
    }

    companion object {
        /** One a second from the start to the end of [WifiCallRoute.SWITCH_WINDOW_MS]. */
        const val MAX_READS = 6
        const val RETRY_GAP_MS = 1_000L
        const val LOG_READ_AFTER_MS = 2_000L
        const val LATE_READ_AFTER_MS = 20_000L
        const val MAX_DECISION_LINES = 8
        /** The recorder's own Telecom read is capped at 400 ms; this bounds the binder call around it. */
        const val ASK_CAP_MS = 1_500L

        private const val DOWN = "v1;transport=UNKNOWN;why=RECORDER_DOWN"
        private const val TIMED_OUT = "v1;transport=UNKNOWN;why=TIMED_OUT"
        private const val BUSY = "v1;transport=UNKNOWN;why=BUSY"
        private val NOT_A_READ = setOf(WifiWhy.BUSY, WifiWhy.TELECOM_BUSY)

        /** `v1;transport=…;why=…`. Null is an older recorder that does not know the key; anything else unreadable is BAD_ANSWER. */
        fun parse(answer: String?): Read {
            if (answer == null) return Read(WifiTransport.UNKNOWN, WifiWhy.RECORDER_NO_ANSWER)
            val fields = answer.trim().split(';').mapNotNull { f -> f.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            val transport = fields["transport"]?.let { t -> WifiTransport.entries.firstOrNull { it.name == t } }
            val why = fields["why"]?.let { w -> WifiWhy.entries.firstOrNull { it.name == w } }
            if (transport == null || why == null) return Read(WifiTransport.UNKNOWN, WifiWhy.BAD_ANSWER)
            val props = fields["props"]?.split(',')?.map { p -> TelecomProp.entries.firstOrNull { it.name == p } ?: TelecomProp.NEW_WORD }?.distinct()?.take(TelecomProp.MAX).orEmpty()
            return Read(transport, why, props)
        }

        fun line(r: Read, readNumber: Int, atMs: Long): SafeLine =
            SafeLine.of(CallSwitchLines.WIFI_TRANSPORT, Arg.code(r.transport), Arg.code(r.why), Arg.count(readNumber), Arg.ms(atMs))

        private fun routeLine(d: WifiCallRoute.Decision, i: WifiCallRoute.Inputs, atStart: Boolean): SafeLine {
            val mode = when {
                !i.audioRead -> CallSwitchLog.ModeLabel.UNKNOWN
                i.mode == AudioManager.MODE_IN_CALL -> CallSwitchLog.ModeLabel.IN_CALL
                i.mode == AudioManager.MODE_IN_COMMUNICATION -> CallSwitchLog.ModeLabel.IN_COMMUNICATION
                i.mode == AudioManager.MODE_NORMAL || i.mode == AudioManager.MODE_RINGTONE -> CallSwitchLog.ModeLabel.NOT_A_CALL
                else -> CallSwitchLog.ModeLabel.UNKNOWN
            }
            return SafeLine.of(
                if (atStart) CallSwitchLines.SHIPPED_ROUTE_START else CallSwitchLines.SHIPPED_ROUTE, Arg.code(d.route), Arg.code(d.reason),
                Arg.code(mode), Arg.flag(i.inCallSeenFirst), Arg.count(i.voiceCallPlayers), Arg.flag(i.voipArmed), Arg.flag(i.bothSidesSetting),
            )
        }

        /** The recorder's answer for [key], bounded; the app's own failures are encoded as answers so [parse] reads one shape. */
        fun ask(key: String): String? {
            val svc = RecorderConnection.service ?: return DOWN
            return when (val r = BoundedCall.run(BoundedName.WIFI_FACTS, ASK_CAP_MS) { svc.diagnosticDump(key, null) }) {
                is BoundedResult.Done -> r.value
                BoundedResult.NoValue -> null
                BoundedResult.TimedOut -> TIMED_OUT
                BoundedResult.Busy -> BUSY
                is BoundedResult.Threw -> DOWN
            }
        }

        private fun askRecorder(): String? = ask(WifiCallingFacts.CALL_KEY)

        /** The report's line: the phone's Wi-Fi Calling setting as the recorder reads it, or why it is unknown. */
        fun settingForReport(ask: (String) -> String? = ::ask): String = when (val a = runCatching { ask(WifiCallingFacts.SETTING_KEY) }.getOrNull()) {
            null -> "unknown (the recorder did not answer: an older recorder, or the read failed)"
            DOWN -> "unknown (recorder not connected)"
            TIMED_OUT -> "unknown (the recorder did not answer in time)"
            BUSY -> "unknown (another read was still running)"
            else -> a
        }
    }
}
