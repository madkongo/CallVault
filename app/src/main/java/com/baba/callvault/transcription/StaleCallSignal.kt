/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.data.LibraryWords
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.CallActivity.AudioModeRead
import com.baba.callvault.services.recording.CallActivity.CallSignals
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * A call hold kept for over an hour is verified with a fresh [CallActivity.readDetailed] (G10-C r2, r1 general M3): this app
 * has had stuck signals (a notice claim never given back). Prevention, not only a line:
 *
 * | Fresh read | Action |
 * |---|---|
 * | only our own in-process signals are on (our notice, our VoIP recording, the VoIP ring memory), the phone's own call state (Telecom, telephony, managed call, audio mode) all off or unread | the hold is released; those signals are ignored by [RunYield] until each reads off once; line `transcription hold released: call signal <s> on for <h> h with no call on the phone` |
 * | a phone signal is on (a real call, or a phone that reports one), or an app call is active (the detector holds one, our app-call recorder runs, or IN_COMMUNICATION with a voice player) | kept; once an hour `transcription still held: CALL for <h> h (signals: <s>)` |
 *
 * Read on the held check only (every 15 min while held), never on the call path.
 */
internal object StaleCallSignal {

    const val AGE_MS = 60L * 60 * 1000
    const val TELL_EVERY_MS = 60L * 60 * 1000
    private const val HOUR_MS = 60L * 60 * 1000

    /** The signals only this process sets, which a fresh read of the phone can contradict. */
    val IN_PROCESS: Set<String> = setOf("notice", "voip", "ring")

    /**
     * An active app call, which [CallActivity.readDetailed] can miss (a WhatsApp call with the audio mode NORMAL, or before our
     * recorder runs): the detector holds one (armed or excluded by a rule), our app-call recorder runs, or the audio mode is
     * IN_COMMUNICATION with a voice-call player. Its name, or null. Any of them keeps the hold (G10-C r2b).
     */
    @androidx.annotation.VisibleForTesting
    internal var appCall: (Context) -> String? = { context ->
        val probe = runCatching {
            context.getSystemService(android.media.AudioManager::class.java)?.let { com.baba.callvault.services.recording.VoipEndProbe.capture(it) }
        }.getOrNull()
        when {
            com.baba.callvault.services.recording.VoipArmState.snapshot().phase != com.baba.callvault.services.recording.VoipArmState.Phase.IDLE -> "appcall"
            com.baba.callvault.services.recording.VoipRecordingCoordinator.isRecording -> "voip"
            probe != null && probe.mode == android.media.AudioManager.MODE_IN_COMMUNICATION && probe.voiceCallPlayers > 0 -> "voiceplayer"
            else -> null
        }
    }

    /** Test seam: the fresh read. */
    @androidx.annotation.VisibleForTesting
    internal var read: (Context) -> CallSignals = { CallActivity.readDetailed(it) }

    /** True when [record]'s call hold is due: its only call signals are our own and the phone shows no call. */
    fun verify(context: Context, record: TranscriptionParking.Parked, nowMs: Long): Boolean {
        // A record from r1 has no time: its clock starts now.
        val heldAt = record.heldAtMs ?: run {
            TranscriptionParking.park(context, record.copy(heldAtMs = nowMs))
            return false
        }
        val age = nowMs - heldAt
        if (age < AGE_MS) return false
        val signals = read(context)
        val on = signals.strong.filterValues { it == true }.keys
        val phone = (on - IN_PROCESS) + (if (signals.audioMode == AudioModeRead.NOT_NORMAL) setOf("mode") else emptySet()) +
            setOfNotNull(appCall(context))
        if (phone.isNotEmpty() || on.isEmpty()) {
            val told = record.toldAtMs
            if (told == null || nowMs - told >= TELL_EVERY_MS) {
                val shown = Arg.list(phone.ifEmpty { setOf("none") }.map { LibraryWords.signal(it) }, ListSep.COMMA_TIGHT)
                CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_STILL_HELD_CALL, Arg.count((age / HOUR_MS).toInt()), shown))
                TranscriptionParking.park(context, record.copy(toldAtMs = nowMs))
            }
            return false
        }
        RunYield.EpisodeStore.addStale(context, on)
        val stuck = Arg.list(on.map { LibraryWords.signal(it) }, ListSep.COMMA_TIGHT)
        CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_HOLD_RELEASED_STALE, stuck, Arg.count((age / HOUR_MS).toInt())))
        return true
    }
}
