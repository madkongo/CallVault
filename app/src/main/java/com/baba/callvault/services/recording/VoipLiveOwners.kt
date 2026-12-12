/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/** Skeleton: the live read never answers, so every judge takes the dump, as before. */
internal object VoipLiveOwners {
    enum class Why { UNKNOWN_ANSWER, PLAYERS_UNREAD, RECORDING_UNREAD, BOTH_UNREAD, NOT_ANSWERED }

    sealed interface Read {
        data class Answered(val owners: VoipNormalModePolicy.Owners) : Read
        data class Unread(val why: Why, val remember: Boolean) : Read
    }

    fun read(parsed: CallCandidatesAnswer.Parsed): Read = Read.Unread(Why.UNKNOWN_ANSWER, remember = true)
}
