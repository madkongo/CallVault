/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.IRecorderService
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines

/** Skeleton: the dump only, as before. */
internal object VoipOwnersReader {

    sealed interface Source {
        object Live : Source
        data class Dump(val why: VoipLiveOwners.Why) : Source
    }

    class Result(val owners: VoipNormalModePolicy.Owners?, val source: Source, val binderThrew: Boolean, val rememberUnread: Boolean)

    fun read(service: IRecorderService, skipLive: Boolean, rememberedWhy: VoipLiveOwners.Why = VoipLiveOwners.Why.UNKNOWN_ANSWER): Result {
        val dump = runCatching { service.diagnosticDump("voip_owners", null) }
        return Result(dump.getOrNull()?.let { VoipNormalModePolicy.parseOwners(it) }, Source.Dump(rememberedWhy), dump.isFailure, false)
    }

    fun sourceLine(tries: Int, source: Source): SafeLine = SafeLine.of(
        VoipLines.DET_JUDGE_SOURCE, Arg.count(tries),
        Arg.line(when (source) {
            Source.Live -> SafeLine.of(VoipLines.DET_SRC_LIVE)
            is Source.Dump -> SafeLine.of(VoipLines.DET_SRC_DUMP, Arg.line(SafeLine.of(whyWord(source.why))))
        }),
    )

    fun pulledLine(reason: VoipNormalModePolicy.PullReason, waitedMs: Long): SafeLine = SafeLine.of(
        VoipLines.DET_JUDGE_PULLED,
        Arg.line(SafeLine.of(if (reason == VoipNormalModePolicy.PullReason.HOST_BACK) VoipLines.DET_PULL_HOST_BACK else VoipLines.DET_PULL_NEW_AUDIO)),
        Arg.ms(waitedMs),
    )

    private fun whyWord(why: VoipLiveOwners.Why): VoipLines = when (why) {
        VoipLiveOwners.Why.UNKNOWN_ANSWER -> VoipLines.DET_SRC_WHY_UNKNOWN_ANSWER
        VoipLiveOwners.Why.PLAYERS_UNREAD -> VoipLines.DET_SRC_WHY_PLAYERS_UNREAD
        VoipLiveOwners.Why.RECORDING_UNREAD -> VoipLines.DET_SRC_WHY_RECORDING_UNREAD
        VoipLiveOwners.Why.BOTH_UNREAD -> VoipLines.DET_SRC_WHY_BOTH_UNREAD
        VoipLiveOwners.Why.NOT_ANSWERED -> VoipLines.DET_SRC_WHY_NOT_ANSWERED
    }
}
