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
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines

/**
 * Who owns the call-voice player and recording, for the normal-mode judge (BabApps #579). Runs on the judge's own thread, never on the
 * main thread.
 *
 * 1. The recorder's live lists first ([IRecorderService.voipCallCandidates], no dump: bounded reflection, about 100 ms at most).
 *    Both lists read or empty is the answer.
 * 2. A list that is unread (SDK 30 and 31 shell cannot read other apps' uids, an old recorder answers "") sends the judge to the
 *    `voip_owners` dump, as before. The caller remembers an unread binder ([Result.rememberUnread]) so later judges skip step 1.
 *
 * TIMEOUT MEANING of the live read: no answer, so the dump decides; it never counts as "nobody is there".
 */
internal object VoipOwnersReader {

    /** The cap on the live read. The recorder bounds its own reflection at 100 ms; this covers the binder and a busy host. */
    const val LIVE_CAP_MS = 1_000L

    sealed interface Source {
        object Live : Source
        data class Dump(val why: VoipLiveOwners.Why) : Source
    }

    /**
     * @param owners null = no answer (the dump failed, timed out or returned nothing, or the binder threw).
     * @param excluded owners the recorder left out of a live answer (platform or host uids, non-call sources); null for a dump answer.
     * @param binderThrew the dump's binder call threw (the host is dying): no dump ran.
     * @param rememberUnread this binder cannot answer the live read; judges on it should pass `skipLive = true` from now on.
     */
    class Result(val owners: VoipNormalModePolicy.Owners?, val source: Source, val binderThrew: Boolean, val rememberUnread: Boolean, val excluded: Int? = null)

    fun read(
        service: IRecorderService,
        skipLive: Boolean,
        rememberedWhy: VoipLiveOwners.Why = VoipLiveOwners.Why.UNKNOWN_ANSWER,
        trace: (SafeLine) -> Unit = {},
    ): Result {
        var why = rememberedWhy
        var remember = false
        if (!skipLive) {
            when (val r = BoundedCall.run(BoundedName.JUDGE_LIVE_READ, LIVE_CAP_MS, log = trace) { service.voipCallCandidates(IntArray(0), false) }) {
                is BoundedResult.Done -> when (val read = VoipLiveOwners.read(CallCandidatesAnswer.parse(r.value))) {
                    is VoipLiveOwners.Read.Answered -> return Result(read.owners, Source.Live, binderThrew = false, rememberUnread = false, excluded = read.excluded)
                    is VoipLiveOwners.Read.Unread -> { why = read.why; remember = read.remember }
                }
                // Busy, timed out, threw, null: unknown. The dump answers this judge; the next one asks the live lists again.
                else -> why = VoipLiveOwners.Why.NOT_ANSWERED
            }
        }
        val dump = runCatching { service.diagnosticDump("voip_owners", null) }
        val owners = dump.getOrNull()?.let { VoipNormalModePolicy.parseOwners(it) }
        return Result(owners, Source.Dump(why), binderThrew = dump.isFailure, rememberUnread = remember)
    }

    /** The always-on line saying which source answered a judge, and why the dump was used when it was. */
    fun sourceLine(tries: Int, source: Source): SafeLine = SafeLine.of(
        VoipLines.DET_JUDGE_SOURCE, Arg.count(tries),
        Arg.line(when (source) {
            Source.Live -> SafeLine.of(VoipLines.DET_SRC_LIVE)
            is Source.Dump -> SafeLine.of(VoipLines.DET_SRC_DUMP, Arg.line(SafeLine.of(whyWord(source.why))))
        }),
    )

    /** The always-on line saying why a waiting judge ran early. */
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
