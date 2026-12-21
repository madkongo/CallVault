/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.WifiCallingFacts
import com.baba.callvault.server.WifiTransport
import com.baba.callvault.server.WifiWhy
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallSwitchLines

/**
 * One carrier call's Wi-Fi proof (BabApps #695): whether Telecom lists the call as a Wi-Fi call, read by the recorder. It stands in for 2.5.1's "IN_CALL
 * seen first" on a Samsung whose Wi-Fi call is IN_COMMUNICATION from the very first read. Used on `cv-route` only; a new one per call.
 *
 * At most [MAX_READS] reads per call, at most one per [RETRY_GAP_MS]; a WIFI answer is kept for the call. Every read says its answer in the always-on log,
 * UNKNOWN with its reason included. UNKNOWN never proves anything.
 */
internal class WifiCallProof(
    private val read: () -> String? = ::askRecorder,
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val log: (SafeLine) -> Unit = {},
) {
    data class Read(val transport: WifiTransport, val why: WifiWhy)

    @Volatile var last: Read = Read(WifiTransport.UNKNOWN, WifiWhy.NOT_READ)
        private set
    @Volatile var reads = 0
        private set
    private var lastAtMs: Long? = null

    /** True only on a WIFI answer. Reads again when allowed; never more than [MAX_READS] times in the call. */
    fun proven(): Boolean {
        if (last.transport != WifiTransport.WIFI) readIfDue()
        return last.transport == WifiTransport.WIFI
    }

    /** The per-call line for a call that never needed the proof: one read [LOG_READ_AFTER_MS] into the capture, when nothing was read yet. */
    fun logOnce(msSinceCaptureStart: Long) {
        if (reads == 0 && msSinceCaptureStart >= LOG_READ_AFTER_MS) readIfDue()
    }

    private var lastDecision: WifiCallRoute.Decision? = null
    private var decisionLines = 0

    /** The shipped route's decision, said when it changes, at most [MAX_DECISION_LINES] times in the call: the reason a call switched or stayed. */
    fun noteDecision(d: WifiCallRoute.Decision) {
        if (d == lastDecision || decisionLines >= MAX_DECISION_LINES) return
        lastDecision = d
        decisionLines++
        log(SafeLine.of(CallSwitchLines.SHIPPED_ROUTE, Arg.code(d.route), Arg.code(d.reason)))
    }

    private fun readIfDue() {
        if (reads >= MAX_READS) return
        val now = clock()
        lastAtMs?.let { if (now - it < RETRY_GAP_MS) return }
        reads++
        lastAtMs = now
        last = runCatching(read).fold({ parse(it) }, { Read(WifiTransport.UNKNOWN, WifiWhy.READ_THREW) })
        log(line(last, reads))
    }

    companion object {
        const val MAX_READS = 3
        const val RETRY_GAP_MS = 1_000L
        const val LOG_READ_AFTER_MS = 2_000L
        const val MAX_DECISION_LINES = 8
        /** The recorder's own Telecom read is capped at 400 ms; this bounds the binder call around it. */
        const val ASK_CAP_MS = 1_500L

        private const val DOWN = "v1;transport=UNKNOWN;why=RECORDER_DOWN"
        private const val TIMED_OUT = "v1;transport=UNKNOWN;why=TIMED_OUT"
        private const val BUSY = "v1;transport=UNKNOWN;why=BUSY"

        /** `v1;transport=…;why=…`. Null is an older recorder that does not know the key; anything else unreadable is BAD_ANSWER. */
        fun parse(answer: String?): Read {
            if (answer == null) return Read(WifiTransport.UNKNOWN, WifiWhy.RECORDER_NO_ANSWER)
            val fields = answer.trim().split(';').mapNotNull { f -> f.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            val transport = fields["transport"]?.let { t -> WifiTransport.entries.firstOrNull { it.name == t } }
            val why = fields["why"]?.let { w -> WifiWhy.entries.firstOrNull { it.name == w } }
            if (transport == null || why == null) return Read(WifiTransport.UNKNOWN, WifiWhy.BAD_ANSWER)
            return Read(transport, why)
        }

        fun line(r: Read, readNumber: Int): SafeLine =
            SafeLine.of(CallSwitchLines.WIFI_TRANSPORT, Arg.code(r.transport), Arg.code(r.why), Arg.count(readNumber))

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
