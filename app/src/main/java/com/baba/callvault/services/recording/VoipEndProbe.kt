/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.VoipLines

/**
 * Snapshots what the app can see of an app call's audio, and writes it to the debug log (#53). It began as
 * a diagnostic; changing a field now changes call decisions, not only logs. The snapshot is read by:
 *  - [VoipCallDetector]: `handBackToPairWatchIfLive` and `pairLiveNow` (keep a normal-mode call alive),
 *    `watchNormalMode` / `watchNormalModeCall`, `normalConfirmRunnable` and `judgeNormalCandidate` (start
 *    and end of normal-mode app calls), the `END` branch and `vcPlayersNow` (voice-player evidence and
 *    the extra start);
 *  - `OrphanRecorderSession`: whether a call is still in progress;
 *  - `WifiCallRoute`: the Wi-Fi-call route inputs (#45).
 *
 * On one Honor phone WhatsApp keeps the audio mode after the far side hangs up, so our recording runs
 * on until the user leaves the chat. The mode is the only end signal we trust (muting must never end a
 * recording), so the question is whether another mute-proof signal ends at hang-up there. On the OP12
 * WhatsApp's speech playback went idle the moment the far side hung up. This logs it, on the
 * reporter's phone, next to the mode.
 *
 * Read from the normal audio callbacks the detector already has: no shell commands during a call.
 * The app sees playback anonymised (no package) and is only shown players that are ACTIVE, so a
 * count is the active count. Measured on the OP12 (2026-10-26): WhatsApp's call audio shows as usage
 * VOICE_COMMUNICATION (2) with content type UNKNOWN (0) — the usage is NOT hidden there, despite what
 * [VoipCallDetector]'s header says — and it vanished 27 ms before the mode left IN_COMMUNICATION.
 * Each player's usage:contentType is logged too, in case another ROM labels it differently.
 */
internal object VoipEndProbe {

    data class Snapshot(
        val mode: Int,
        /** Active voice-call players (usage VOICE_COMMUNICATION) — a call app's far side. */
        val voiceCallPlayers: Int,
        /** Every active player, as sorted "usage:contentType" pairs. */
        val playerKinds: List<String>,
        /** Recordings from the voice-call microphone source (WhatsApp's, and possibly ours). */
        val voiceCommRecorders: Int,
        /**
         * The call-voice audio the app sees, keyed for the judge's change signal (BabApps #579 round 3; a constructor value since round 4, L10).
         * The end-of-call probe leaves it out when it compares snapshots ([isWorthLogging]): a new piid must not make it write a line.
         */
        internal val vcSig: VoipJudgeSignal.Sig = VoipJudgeSignal.Sig.EMPTY,
    )

    fun capture(audioManager: AudioManager, strict: Boolean = false): Snapshot {
        val players = runCatching { audioManager.activePlaybackConfigurations }.getOrElse { if (strict) throw it else emptyList() }
        val recorders = runCatching { audioManager.activeRecordingConfigurations }.getOrElse { if (strict) throw it else emptyList() }
        val voicePlayers = players.filter { it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION }
        val voiceRecordings = recorders.filter { it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION }
        return Snapshot(
            mode = audioManager.mode,
            voiceCallPlayers = voicePlayers.size,
            playerKinds = players.map { "${it.audioAttributes.usage}:${it.audioAttributes.contentType}" }.sorted(),
            voiceCommRecorders = voiceRecordings.size,
            // A player is read through its text (its piid is not in the public API); a text that cannot be read is an unparsed player, still counted.
            vcSig = VoipJudgeSignal.sigOf(
                voicePlayers.map { runCatching { it.toString() }.getOrDefault("") },
                voiceRecordings.map { it.clientAudioSessionId to it.clientAudioSource },
            ),
        )
    }

    fun describe(s: Snapshot): String {
        val kinds = if (s.playerKinds.isEmpty()) "" else s.playerKinds.joinToString(",", " [", "]")
        return "mode=${modeName(s.mode)} vcPlay=${s.voiceCallPlayers} " +
            "players=${s.playerKinds.size}$kinds vcRec=${s.voiceCommRecorders}"
    }

    /** [describe] as a typed line: the mode is a closed word (or `mode<n>`), the rest are counts and the players' usage:contentType pairs. */
    fun line(s: Snapshot): SafeLine {
        val mode = when (s.mode) {
            AudioManager.MODE_NORMAL -> VoipLines.PROBE_MODE_NORMAL
            AudioManager.MODE_RINGTONE -> VoipLines.PROBE_MODE_RINGTONE
            AudioManager.MODE_IN_CALL -> VoipLines.PROBE_MODE_IN_CALL
            AudioManager.MODE_IN_COMMUNICATION -> VoipLines.PROBE_MODE_IN_COMMUNICATION
            AudioManager.MODE_CALL_SCREENING -> VoipLines.PROBE_MODE_CALL_SCREENING
            else -> null
        }
        val modeArg = if (mode != null) Arg.line(SafeLine.of(mode)) else Arg.line(SafeLine.of(VoipLines.PROBE_MODE_OTHER, Arg.status(s.mode)))
        val kinds = if (s.playerKinds.isEmpty()) SafeLine.of(CallLines.WORD_EMPTY)
        else SafeLine.of(VoipLines.PROBE_KINDS, Arg.list(s.playerKinds.map { kind -> kindArg(kind) }, ListSep.COMMA_TIGHT))
        return SafeLine.of(VoipLines.PROBE_LINE, modeArg, Arg.count(s.voiceCallPlayers), Arg.count(s.playerKinds.size), Arg.line(kinds), Arg.count(s.voiceCommRecorders))
    }

    /** A player's `usage:contentType` pair: two platform ints; anything that is not that pair is foreign text, a skeleton. */
    private fun kindArg(kind: String): Arg {
        val parts = kind.split(':')
        val usage = parts.getOrNull(0)?.toIntOrNull()
        val content = parts.getOrNull(1)?.toIntOrNull()
        return if (parts.size == 2 && usage != null && content != null) Arg.line(SafeLine.of(VoipLines.PROBE_KIND, Arg.status(usage), Arg.status(content)))
        else Arg.skeleton(kind)
    }

    fun modeName(mode: Int): String = when (mode) {
        AudioManager.MODE_NORMAL -> "NORMAL"
        AudioManager.MODE_RINGTONE -> "RINGTONE"
        AudioManager.MODE_IN_CALL -> "IN_CALL"
        AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
        AudioManager.MODE_CALL_SCREENING -> "CALL_SCREENING"
        else -> "mode$mode"
    }

    /** Only changes are logged; the heartbeat covers "nothing changed for a while". */
    fun isWorthLogging(previous: Snapshot?, current: Snapshot): Boolean = previous?.copy(vcSig = current.vcSig) != current
}
