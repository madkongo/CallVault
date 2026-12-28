/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallCandidatesAnswer.State

/**
 * The normal-mode judge's first source (BabApps #579): the recorder's live audio lists (`voipCallCandidates`, no dump), read as the
 * players and recordings the `voip_owners` dump would list. Both lists READ or EMPTY is an answer. Anything else is UNREAD (SDK 30 and
 * 31 shell lacks MODIFY_AUDIO_ROUTING so the uids read -1, an old recorder answers ""): never read as EMPTY, the judge then takes the dump.
 */
internal object VoipLiveOwners {

    /** Why the live lists did not decide, as the closed words of the always-on source line. */
    enum class Why { UNKNOWN_ANSWER, PLAYERS_UNREAD, RECORDING_UNREAD, BOTH_UNREAD, NOT_ANSWERED }

    sealed interface Read {
        /** [excluded]: how many owners the recorder left out as platform or host uids or non-call sources (`filtered=` of the answer). */
        data class Answered(val owners: VoipNormalModePolicy.Owners, val excluded: Int = 0) : Read

        /** [remember]: the binder cannot answer (a platform fact), so later judges on it go straight to the dump. A reflection timeout is not remembered. */
        data class Unread(val why: Why, val remember: Boolean) : Read
    }

    private const val USAGE_VOICE_COMMUNICATION = "USAGE_VOICE_COMMUNICATION"

    /** The live lists do not carry a content type; the owners line then shows it as unrecognised. */
    private const val CONTENT_NOT_TOLD = "?"

    fun read(parsed: CallCandidatesAnswer.Parsed): Read {
        if (parsed.unknown) return Read.Unread(Why.UNKNOWN_ANSWER, remember = true)
        val playersRead = parsed.playState == State.READ || parsed.playState == State.EMPTY
        val capturesRead = parsed.capState == State.READ || parsed.capState == State.EMPTY
        if (playersRead && capturesRead) return Read.Answered(ownersOf(parsed), parsed.filtered)
        val why = when {
            !playersRead && !capturesRead -> Why.BOTH_UNREAD
            !playersRead -> Why.PLAYERS_UNREAD
            else -> Why.RECORDING_UNREAD
        }
        // The mode owner reads "unread" only when the reflection pass itself failed (a timeout); on SDK 30 and 31 it reads "not-read".
        val reflectionFailed = parsed.modeState == State.UNREAD && !playersRead && !capturesRead
        return Read.Unread(why, remember = !reflectionFailed)
    }

    private fun ownersOf(parsed: CallCandidatesAnswer.Parsed) = VoipNormalModePolicy.Owners(
        players = parsed.players.map { VoipNormalModePolicy.Player(it, USAGE_VOICE_COMMUNICATION, CONTENT_NOT_TOLD) },
        recorders = parsed.caps.map { VoipNormalModePolicy.Recorder(it.uid, null, sourceWord(it.source)) },
    )

    /** The recorder's short capture name back to the dump's AudioSource name; a name this table lacks is "?" (never mistaken for VOICE_COMMUNICATION). */
    private fun sourceWord(short: String): String = when (short) {
        CallCandidatesAnswer.VC -> "VOICE_COMMUNICATION"
        "MIC", "DEFAULT", "CAMCORDER", "UNPROCESSED", "HOTWORD", "ECHO_REFERENCE" -> short
        "PERFORMANCE" -> "VOICE_PERFORMANCE"
        "RECOGNITION" -> "VOICE_RECOGNITION"
        "SUBMIX" -> "REMOTE_SUBMIX"
        else -> "?"
    }
}
