/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger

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
 * The dump's text format is NOT yet verified on a real phone (see the report): [parse] is deliberately tolerant.
 *
 * Read at call start (async, see the recording service), on the keep-alive tick while idle, and when Home opens. The result
 * is cached as one immutable object, so the notification and the Home card can ask on the main thread without any I/O.
 */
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

    fun parse(dump: String?): State {
        if (dump.isNullOrBlank()) return State.UNKNOWN
        val answers = MIC_ENABLED.findAll(dump).map { it.groupValues[1].equals("true", ignoreCase = true) }.toList()
        return when {
            answers.isEmpty() -> State.UNKNOWN
            answers.any { it } -> State.BLOCKED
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
        val outcome = BoundedCall.run("cv-mic-privacy-read", READ_CAP_MS, { AppLogger.w(TAG, it) }, queueMs = READ_QUEUE_MS) {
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

    private fun logChange(context: Context, state: State, text: String?, reason: String) {
        val line = when (state) {
            State.BLOCKED -> "Microphone access toggle: OFF in quick settings: the microphone is switched off for apps ($reason)"
            State.ALLOWED -> "Microphone access toggle: on ($reason)"
            State.UNKNOWN -> "Microphone access toggle: unreadable ($reason), the shell said: ${unreadableSnippet(text)}"
        }
        runCatching { TransportTimeline.event(context, line) }
            .onFailure { AppLogger.w(TAG, "Could not write the toggle line: ${it.message}") }
    }

    /** The system's privacy settings, where "Microphone access" lives; Settings itself when this phone has no such page. */
    fun openPrivacySettings(context: Context) {
        val privacy = Intent(Settings.ACTION_PRIVACY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(privacy) }.onFailure {
            runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { e -> AppLogger.w(TAG, "Could not open settings: ${e.message}") }
        }
    }

    internal fun forgetForTest() {
        held.set(Held(Reading(State.UNKNOWN, 0L), null))
    }
}
