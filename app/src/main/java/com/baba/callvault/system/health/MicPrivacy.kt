/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.integrations.adb.BoundedName

/**
 * The quick-settings "Microphone access" toggle (Android's sensor privacy), BabApps #409.
 *
 * With it off Android zeroes the near side AND silences the far side of a call recording, and a later switch-on does not
 * always bring the capture back (field KB G4). Nothing read it, so the call was saved as "no sound" with no reason.
 *
 * **How it is read.** The app process cannot: the platform's reader needs a system permission. The recorder's shell can
 * (`dumpsys sensor_privacy`, fixed key `sensor_privacy` in [com.baba.callvault.server.DiagnosticDumps]), so the answer
 * travels back over the binder like the other shell reads. No SDK_INT gate: the dump is asked for and parsed, and an answer
 * that does not parse is [State.UNKNOWN] and is logged with what the shell said, so the real format is learned from a report.
 * [parse] reads the OP9's real toggle-block format (BabApps #432, pinned in MicPrivacyParseTest) and stays tolerant of the older
 * forms; an answer that does not parse is [State.UNKNOWN] and is logged, so the next phone's format is learned from a report.
 *
 * Read at call start (async, see the recording service), on the keep-alive tick while idle, and when Home opens. The result
 * is cached as one immutable object, so the notification and the Home card can ask on the main thread without any I/O.
 */
/** What a state means as a reading: true blocked, false allowed, null NO reading (an unreadable dump is unknown, never allowed). */
fun MicPrivacy.State?.blockedOrNull(): Boolean? = when (this) {
    MicPrivacy.State.BLOCKED -> true
    MicPrivacy.State.ALLOWED -> false
    MicPrivacy.State.UNKNOWN, null -> null
}

object MicPrivacy {

    enum class State { BLOCKED, ALLOWED, UNKNOWN }

    private data class Reading(val state: State, val atElapsedMs: Long)

    /** The last reading and the key of the last line logged, published together so they can never be seen half updated. */
    private data class Held(val reading: Reading, val loggedKey: String?)

    private const val TAG = "CV:MicPrivacy"
    private const val DUMP_KEY = "sensor_privacy"
    private const val READ_CAP_MS = 6_000L
    private const val READ_QUEUE_MS = 2_000L

    /** A reading older than this is not a claim about now: a stopped keep-alive must not leave a stale warning up. */
    const val MAX_AGE_MS = 30 * 60 * 1000L

    /** How much of an unreadable answer goes to the report: enough to see the format, no more. */
    private const val SNIPPET_CHARS = 240

    private val held = java.util.concurrent.atomic.AtomicReference(Held(Reading(State.UNKNOWN, 0L), null))
    private val last: Reading get() = held.get().reading

    // sensor 1 is the microphone (SensorPrivacyManager.Sensors.MICROPHONE); "enabled" is sensor privacy enabled = blocked.
    // Tolerates one-line (`sensor=1 is_enabled=true`), proto-text across lines (`sensor: 1` / `is_enabled: true` inside braces),
    // XML attributes and named sensors. The gap may cross lines but never a brace or tag, so a camera block cannot lend its answer.
    private val MIC_ENABLED = Regex(
        """sensor\W{0,3}(?:sensor_)?(?:1|microphone|mic)\b[^{}<>]{0,80}?enabled\W{0,3}(true|false)""",
        RegexOption.IGNORE_CASE,
    )

    // The OP9 (ColorOS, Android 14) prints `users={ user_id=0 sensors={ sensor=1 toggles={ toggle_type=1 state_type=1 last_change=... } } }`
    // (BabApps #432, measured 2026-11-26). toggle_type: 1 software, 2 hardware. state_type is SensorPrivacyManager.StateTypes:
    // 1 / ENABLED = sensor privacy enabled = the microphone BLOCKED; 2 / DISABLED = allowed.
    private val MIC_SENSOR_HEAD = Regex("""\bsensor\s*[=:]\s*(?:sensor_)?(?:1|microphone|mic)\b""", RegexOption.IGNORE_CASE)
    private val ANY_SENSOR_HEAD = Regex("""\bsensor\s*[=:]\s*\w""", RegexOption.IGNORE_CASE)
    private val TOGGLE_STATE = Regex("""state_type\s*[=:]\s*(\w+)""", RegexOption.IGNORE_CASE)

    private val USER_ID = Regex("""\buser_id\s*[=:]\s*(\d+)""", RegexOption.IGNORE_CASE)

    /**
     * Only the current user's (user 0's) part of the dump: another user's or a work profile's toggle is not the one that silences
     * this call. A dump with no user markers is taken whole; markers with no user 0 are null (unknown).
     */
    private fun currentUserPart(dump: String): String? {
        val marks = USER_ID.findAll(dump).toList()
        if (marks.isEmpty()) return dump
        val mine = marks.indexOfFirst { it.groupValues[1] == "0" }
        if (mine < 0) return null
        val end = marks.getOrNull(mine + 1)?.range?.first ?: dump.length
        return dump.substring(marks[mine].range.first, end)
    }

    fun parse(fullDump: String?): State {
        if (fullDump.isNullOrBlank()) return State.UNKNOWN
        val dump = currentUserPart(fullDump) ?: return State.UNKNOWN
        toggleBlockAnswer(dump)?.let { return it }
        val answers = MIC_ENABLED.findAll(dump).map { it.groupValues[1].equals("true", ignoreCase = true) }.toList()
        return when {
            answers.isEmpty() -> State.UNKNOWN
            answers.any { it } -> State.BLOCKED
            else -> State.ALLOWED
        }
    }

    /**
     * The toggle-block form: BLOCKED when any toggle (software or hardware) of the microphone sensor reads state 1, ALLOWED when
     * every toggle read 2, null when the dump has no microphone block or no toggle state it can read. The block ends at the brace
     * that closes the sensor's own entry (or at the next `sensor=`), so a camera block can never lend its answer.
     */
    private fun toggleBlockAnswer(dump: String): State? {
        val blocked = ArrayList<Boolean>()
        for (head in MIC_SENSOR_HEAD.findAll(dump)) {
            var block = dump.substring(head.range.last + 1)
            var depth = 0
            val end = block.indexOfFirst { c ->
                when (c) {
                    '{' -> { depth++; false }
                    '}' -> if (depth == 0) true else { depth--; false }
                    else -> false
                }
            }
            if (end >= 0) block = block.substring(0, end)
            ANY_SENSOR_HEAD.find(block)?.let { block = block.substring(0, it.range.first) }
            for (state in TOGGLE_STATE.findAll(block)) {
                when (state.groupValues[1].lowercase()) {
                    "1", "enabled", "true" -> blocked += true
                    "2", "disabled", "false" -> blocked += false
                }
            }
        }
        return when {
            blocked.isEmpty() -> null
            blocked.any { it } -> State.BLOCKED
            else -> State.ALLOWED
        }
    }

    /** Main-thread safe: the cached answer, only while it is recent. */
    fun isBlocked(): Boolean {
        val reading = last
        return reading.state == State.BLOCKED && SystemClock.elapsedRealtime() - reading.atElapsedMs <= MAX_AGE_MS
    }

    /** True when the last reading is older than [maxAgeMs] (or there is none). */
    fun isStale(maxAgeMs: Long): Boolean {
        val reading = last
        return reading.atElapsedMs == 0L || SystemClock.elapsedRealtime() - reading.atElapsedMs > maxAgeMs
    }

    /**
     * Asks the recorder and caches the answer; the state it read, or null when nothing new was read (no recorder, a busy or a
     * hung read), so a caller that needs a reading from NOW is never handed an old one. BLOCKS (a binder call): never on the
     * main thread. Every change, and every answer that cannot be read, goes to the always-on log.
     */
    fun readNow(context: Context, reason: String): State? {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
            ?: return null
        val outcome = BoundedCall.run(BoundedName.MIC_PRIVACY_READ, READ_CAP_MS, { AppLogger.w(TAG, it.render()) }, queueMs = READ_QUEUE_MS) {
            recorder.diagnosticDump(DUMP_KEY, null)
        }
        val text = (outcome as? BoundedResult.Done)?.value
        if (outcome !is BoundedResult.Done && outcome !is BoundedResult.NoValue) return null
        val state = parse(text)
        val key = if (state == State.UNKNOWN) unreadableSnippet(text) else state.name
        val before = held.getAndUpdate { Held(Reading(state, SystemClock.elapsedRealtime()), key) }
        if (key != before.loggedKey) logChange(context, state, text, reason)
        return state
    }

    /** [readNow], keeping the last answer when nothing new could be read. */
    fun refresh(context: Context, reason: String): State = readNow(context, reason) ?: last.state

    /** True when the last reading, if it says BLOCKED, was taken at or after [sinceElapsedMs] (a reading from this call). */
    fun blockedSince(sinceElapsedMs: Long): Boolean = last.let { it.state == State.BLOCKED && it.atElapsedMs >= sinceElapsedMs }

    /** [refresh] only when the last reading is older than [maxAgeMs]. Blocking, like [refresh]. */
    fun refreshIfStale(context: Context, reason: String, maxAgeMs: Long): State =
        if (isStale(maxAgeMs)) refresh(context, reason) else last.state

    private fun unreadableSnippet(text: String?): String =
        text?.replace(Regex("\\s+"), " ")?.trim()?.take(SNIPPET_CHARS)?.ifEmpty { null } ?: "nothing"

    private fun shellSaid(text: String?): Arg {
        val snippet = unreadableSnippet(text)
        return if (text == null || snippet == "nothing") Arg.line(SafeLine.of(SystemLines.MIC_SAID_NOTHING)) else Arg.skeleton(snippet)
    }

    /**
     * The reasons the callers give for a read, each a word of ours. MicPrivacyReasonsTest holds this list to every reason literal at the
     * call sites, so a new caller word fails the build there. A reason that is not listed anyway (a path the test cannot see) is never
     * bucketed as "another reason": the line carries a salted key of it and its length, so reports can still tell reasons apart.
     */
    internal val KNOWN_REASONS: Map<String, SystemLines> = mapOf(
        "Home shown" to SystemLines.MIC_R_HOME_SHOWN,
        "a capture channel went to zeros" to SystemLines.MIC_R_ZEROS,
        "call end" to SystemLines.MIC_R_CALL_END,
        "app call end" to SystemLines.MIC_R_APP_CALL_END,
        "keep-alive tick" to SystemLines.MIC_R_KEEPALIVE,
        "call start" to SystemLines.MIC_R_CALL_START,
        "call, 6 s in" to SystemLines.MIC_R_CALL_6S,
    )

    /** The reason's word, or for an unlisted one its salted key and length (never the text, never a shared bucket word). */
    internal fun reasonLine(reason: String): SafeLine =
        KNOWN_REASONS[reason]?.let { SafeLine.of(it) } ?: SafeLine.of(SystemLines.MIC_R_UNLISTED, Arg.key(reason), Arg.count(reason.length))

    private fun logChange(context: Context, state: State, text: String?, reason: String) {
        val why = Arg.line(reasonLine(reason))
        val line: SafeLine = when (state) {
            State.BLOCKED -> SafeLine.of(SystemLines.MIC_TOGGLE_BLOCKED, why)
            State.ALLOWED -> SafeLine.of(SystemLines.MIC_TOGGLE_ON, why)
            // The shell's answer is foreign text: a skeleton of its first words, never the raw line.
            State.UNKNOWN -> SafeLine.of(SystemLines.MIC_TOGGLE_UNREADABLE, why, shellSaid(text))
        }
        runCatching { TransportTimeline.event(context, line) }
            .onFailure { AppLogger.w(TAG, SafeLine.of(SystemLines.MIC_TOGGLE_LINE_WRITE_FAILED, Arg.failure(it)).render()) }
    }

    /** The system's privacy settings, where "Microphone access" lives; Settings itself when this phone has no such page. */
    fun openPrivacySettings(context: Context) {
        val privacy = Intent(Settings.ACTION_PRIVACY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(privacy) }.onFailure {
            runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { e -> AppLogger.w(TAG, SafeLine.of(SystemLines.MIC_SETTINGS_OPEN_FAILED, Arg.failure(e)).render()) }
        }
    }

    internal fun forgetForTest() {
        held.set(Held(Reading(State.UNKNOWN, 0L), null))
    }
}
