/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.FailureReason

/** Which capture path produced the file. Every path is judged by the same [CallVerdict.judge]. */
enum class CapturePath { DIRECT, HANDOFF, HANDOFF_LATE, SCRCPY_DAEMON, SCRCPY_LOCAL, VOIP }

/** Whether the container was finished cleanly. Anything but [FINALISED] is never Verified. */
enum class FinishState { FINALISED, UNFINALISED, FAILED_RAW_KEPT, UNKNOWN }

/** A stretch of the call, in ms from the start of the capture (both ends inclusive of the samples that saw it). */
data class Span(val fromMs: Long, val toMs: Long) {
    val lengthMs: Long get() = (toMs - fromMs).coerceAtLeast(0L)
}

/** Whether the call had connected, read from the call itself and never from a setting that may have changed since. */
sealed interface Connection {
    /** Connected; the capture holds [answerOffsetMs] of ringing or dialling before the answer (0 when it began at the answer). */
    data class Yes(val answerOffsetMs: Long) : Connection

    /** The call rang out, was rejected or never connected. */
    data object No : Connection

    /** Could not be read (no call-log permission, no row yet, an unknown direction). */
    data object Unknown : Connection
}

/**
 * What an app-call capture measured about its two sides.
 *
 * [lateStart] (BabApps #500): the recording was started by a recorder that connected AFTER the call began
 * ([com.baba.callvault.services.recording.VoipStartRecovery]). Its far side must then be PROVEN, never assumed: [farMeasured] is
 * false when the recorder could not answer "was the far party heard" (an unread answer reads as heard for an ordinary start, "never
 * cry wolf"), and for a late start that is not proof. Both default to today's meaning.
 */
data class VoipFacts(val farHeard: Boolean?, val lateStart: Boolean = false, val farMeasured: Boolean = true)

/**
 * One immutable per-call snapshot, taken when the call ends and read by nothing else but [CallVerdict.judge]. All times are
 * ms from the start of the capture, so spans, readings and the level record share one clock.
 */
data class CallFacts(
    val path: CapturePath,
    val finish: FinishState,
    val sizeBytes: Long,
    val daemonLost: Boolean = false,
    val handoffEnded: Boolean = false,
    val retryWindows: List<IntRange> = emptyList(),
    /** What each 100 ms window of each channel sounded like; null when the path measured nothing. */
    val track: CaptureLevelTrack? = null,
    val connection: Connection = Connection.Unknown,
    /** Stretches where the microphone was muted (by the user or another app: the platform does not say who). */
    val muteSpans: List<Span> = emptyList(),
    val holdSpans: List<Span> = emptyList(),
    /** Stretches where the hold state could not be read. */
    val holdUnknownSpans: List<Span> = emptyList(),
    /** The last time a hold read succeeded and said "not held" (-1 never). */
    val holdKnownNotHeldAtMs: Long = -1L,
    /** False for a recorder that cannot report the live zero run: the hold state of a long zero tail is then unknown. */
    val zeroRunSupported: Boolean = true,
    /** When each Microphone-access reading in the call said BLOCKED. */
    val micBlockedAtMs: List<Long> = emptyList(),
    /** When each Microphone-access reading in the call said ALLOWED: a blocked reading holds only until the next of these. */
    val micAllowedAtMs: List<Long> = emptyList(),
    /** The longest run of failed capture reads, in ms (0 = none or not reported). */
    val readFaultMs: Long = 0L,
    val voip: VoipFacts? = null,
    /** The cause to name when every channel was silent and nothing more specific was found (route, another app). */
    val noSoundReason: FailureReason = FailureReason.NO_SOUND,
    /**
     * The older whole-call peak the recorder sends beside the record, for a path that sends no record: the loudest sample on any
     * channel (-1 = not measured) and the length it covered. Only used to still name a call that was silent from end to end.
     */
    val legacyLoudest: Int = -1,
    val legacyMillis: Long = 0L,
    /** How many Microphone-access readings were taken in this call (the verdict line reports it). */
    val micReads: Int = 0,
    /** Where the answer offset came from: start, answer-wait, call-log or none. For the verdict line only. */
    val offsetSource: String = "none",
    /**
     * Which capture channel is YOUR side, or null when that is not known. An app call builds its stereo with the near side on channel
     * 0, so it is 0; a carrier call's channel order is an OEM decision, so it is null unless the app has learned it.
     */
    val nearChannel: Int? = null,
    /** Where [nearChannel] came from (override, learned, app, unknown): for the verdict line. */
    val nearSource: String = "unknown",
    /**
     * Audio at the end of the call that was LOST: the native drain had to drop it when its final flush was abandoned (round 2,
     * B1-3). Not G02-A's TRUNCATED (a capped level record over complete audio). 0 when nothing was dropped.
     */
    val droppedTailMs: Long = 0L,
    /**
     * The [track] was measured from a decoded lossy file (the scrcpy fallback, §2e), not from the captured samples: it supports
     * "heard" or "no sound" only, never the exact-zero rules (brief correction 6).
     */
    val trackLossy: Boolean = false,
    /** The capture's read or encode thread died (BabApps #185, C38): the call is never Verified. Not the counted read faults of [readFaultMs]. */
    val captureThreadDied: Boolean = false,
    /** BabApps #685: whether the recorder helper died during the call and what that did to it (null: not watched), and when, in ms into the recording. */
    val helperDeath: HelperDeath? = null,
    val helperDiedAtMs: Long = -1L,
) {
    /** The first moment worth judging: after the ringing, or 0. */
    companion object {
        /** The near channel is known for certain (we own the layout: the app-call capture). */
        const val NEAR_CERTAIN = "app"
    }

    val judgedFromMs: Long get() = (connection as? Connection.Yes)?.answerOffsetMs ?: 0L
}

/** Where the answer offset came from, for the verdict line only (a closed list; anything else reads `other`). */
enum class OffsetSource(override val logKey: String) : com.baba.callvault.utils.safelog.LogKeyed {
    NONE("none"), ANSWER_WAIT("answer-wait"), START("start"), CALL_LOG("call-log"), CALL_LOG_PENDING("call-log-pending"), APP_CALL("app-call"), OTHER("other");

    companion object {
        fun of(text: String): OffsetSource = entries.firstOrNull { it.logKey == text } ?: OTHER
    }
}

/** Where the near channel came from, for the verdict line only (a closed list; anything else reads `other`). */
enum class NearSource(override val logKey: String) : com.baba.callvault.utils.safelog.LogKeyed {
    OVERRIDE("override"), LEARNED("learned"), UNKNOWN("unknown"), APP("app"), OTHER("other");

    companion object {
        fun of(text: String): NearSource = entries.firstOrNull { it.logKey == text } ?: OTHER
    }
}
