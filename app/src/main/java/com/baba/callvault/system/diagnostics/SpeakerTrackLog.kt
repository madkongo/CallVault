/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.data.transcripts.CapturedSpeakerTurns
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.speakers.SpeakerChannel
import com.baba.callvault.server.speakers.SpeakerTurnCodec
import com.baba.callvault.server.speakers.StereoSeparation
import com.baba.callvault.services.recording.MixResult
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines

/** End snapshots only. A BOTH turn alone says nothing about pre-encode channel separation. */
internal object SpeakerTrackLog {
    private enum class Word { ok, skipped, timeout, error, blank, unknown, late, empty, mono, invalid, none, unavailable }

    private inline fun record(context: Context, build: () -> SafeLine) {
        try {
            CallEndLog.record(context, build())
        } catch (_: Throwable) {
            runCatching { AppLogger.w("CV:SpeakerTurns", "Could not log speaker diagnostics") }
        }
    }

    fun carrier(context: Context, name: String?, mix: MixResult) {
        if (mix.path == CapturePath.SCRCPY_LOCAL || mix.path == CapturePath.SCRCPY_DAEMON) return
        record(context) {
            val turns = mix.speakerTurns.ifBlank { CapturedSpeakerTurns.peek(mix.captureSessionId) }
            track(name.orEmpty(), mix.path, mix.speakerLevels ?: mix.levels?.takeUnless { it.lossy }, turns, mix.speakerLate, mix.speakerReadFailed)
        }
    }

    fun voip(context: Context, name: String?, levels: CaptureLevels?, turns: String, late: Boolean, failed: Boolean = false) =
        record(context) { track(name.orEmpty(), CapturePath.VOIP, levels, turns, late, failed) }

    fun store(context: Context, name: String, success: Boolean?) = record(context) { collection(name, success) }

    // null means collection was blank and no upsert was attempted.
    fun collection(name: String, success: Boolean?): SafeLine = SafeLine.of(
        CallEndLines.SPEAKER_STORE, Arg.recording(name, stampOnly = true),
        Arg.code(if (success == null) Word.blank else Word.ok),
        Arg.code(when (success) { true -> Word.ok; false -> Word.error; null -> Word.unknown }),
    )

    fun track(
        name: String, path: CapturePath, levels: CaptureLevels?, encoded: String, late: Boolean = false, failed: Boolean = false,
        separation: StereoSeparation = StereoSeparation.UNKNOWN,
    ): SafeLine {
        val handoffLate = path == CapturePath.HANDOFF_LATE
        val turns = SpeakerTurnCodec.decode(encoded)
        val end = levels?.millis
        val invalid = encoded.isNotBlank() && (turns.firstOrNull()?.startMs != 0L ||
            turns.zipWithNext().any { (a, b) -> b.startMs <= a.startMs } ||
            (end != null && turns.last().startMs > end))
        val (publish, reason) = when {
            failed -> Word.error to Word.unavailable
            invalid -> Word.error to Word.invalid
            turns.isNotEmpty() -> Word.ok to Word.none
            levels?.channels == 1 -> Word.skipped to Word.mono
            late || handoffLate -> Word.timeout to Word.late
            levels == null -> Word.unknown to Word.unavailable
            else -> Word.skipped to Word.empty
        }
        val known = publish == Word.ok || publish == Word.skipped
        val totals = LongArray(SpeakerChannel.entries.size)
        if (known && end != null) turns.forEachIndexed { index, turn ->
            val until = turns.getOrNull(index + 1)?.startMs ?: end
            totals[turn.channel.ordinal] += until - turn.startMs
        }
        fun duration(channel: SpeakerChannel): Arg =
            if (known && end != null) Arg.ms(totals[channel.ordinal]) else Arg.code(Word.unknown)
        return SafeLine.of(
            CallEndLines.SPEAKER_TRACK, Arg.recording(name, stampOnly = true),
            Arg.code(if (handoffLate) CapturePath.HANDOFF else path),
            count(levels?.channels), count(levels?.encodeChannels), Arg.code(separation),
            count(if (known) (turns.size - 1).coerceAtLeast(0) else null),
            duration(SpeakerChannel.A), duration(SpeakerChannel.B), duration(SpeakerChannel.BOTH), duration(SpeakerChannel.SILENCE),
            Arg.code(publish), Arg.code(reason),
        )
    }

    private fun count(n: Int?): Arg = Arg.count(n ?: 0).takeIf { n != null } ?: Arg.code(Word.unknown)
}
