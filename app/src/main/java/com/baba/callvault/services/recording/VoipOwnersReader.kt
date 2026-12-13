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
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines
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

    /** The cap on the dump fallback (BabApps #579 round 3): above the host's own 21 s bound, so the host's answer, empty or not, is the one that counts. */
    const val DUMP_CAP_MS = 25_000L

    /** The dump's cap in force; a test shortens it. */
    @Volatile internal var dumpCapMs = DUMP_CAP_MS

    /** Stuck dump threads allowed in all (I9): one per binder, and never more than this, so binders that keep coming back cannot pile them up. */
    const val MAX_STUCK_DUMPS = 2

    /** The dump slot of a recorder binder (I9): its identity, so a rebound binder gets a fresh slot. Never said in a line. */
    fun slotOf(service: IRecorderService): String? = runCatching { System.identityHashCode(service.asBinder()).toString() }.getOrNull()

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
    class Result(
        val owners: VoipNormalModePolicy.Owners?,
        val source: Source,
        val binderThrew: Boolean,
        val rememberUnread: Boolean,
        val excluded: Int? = null,
        val dump: DumpOutcome? = null,
    )

    /**
     * How the dump fallback ended; null in a [Result] when the live lists answered. [DEFERRED]: the dump was needed but its floor is not
     * reached (round 4: the judge started on time, its dump waits), so no dump ran.
     */
    enum class DumpOutcome { ANSWERED, NO_ANSWER, THREW, TIMED_OUT, BUSY, DEFERRED }

    /**
     * [dumpAllowed]: false when the dump floor holds the dump back; a judge that needs the dump then ends [DumpOutcome.DEFERRED].
     * [slot]: the binder's dump slot ([slotOf]); null shares one slot (a binder whose identity could not be read).
     */
    fun read(
        service: IRecorderService,
        skipLive: Boolean,
        rememberedWhy: VoipLiveOwners.Why = VoipLiveOwners.Why.UNKNOWN_ANSWER,
        trace: (SafeLine) -> Unit = {},
        dumpAllowed: Boolean = true,
        slot: String? = slotOf(service),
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
        if (!dumpAllowed) return Result(null, Source.Dump(why), binderThrew = false, rememberUnread = remember, dump = DumpOutcome.DEFERRED)
        // Its own name and its own cap (BabApps #579 round 3): the host's dump gives up at about 21 s, so a null before this is the host's own answer.
        // A hung binder takes its own slot (round 4, I9): every later judge on THAT binder finds it busy, a rebound binder gets a fresh one,
        // and no more than MAX_STUCK_DUMPS threads are ever stuck.
        if (dumpSlotsFull(slot)) {
            return Result(null, Source.Dump(why), binderThrew = false, rememberUnread = remember, dump = DumpOutcome.BUSY)
        }
        val outcome: DumpOutcome
        var text: String? = null
        when (val r = BoundedCall.run(BoundedName.JUDGE_DUMP, dumpCapMs, log = trace, slot = slot) { service.diagnosticDump("voip_owners", null) }) {
            is BoundedResult.Done -> { text = r.value; outcome = DumpOutcome.ANSWERED }
            BoundedResult.NoValue -> outcome = DumpOutcome.NO_ANSWER
            is BoundedResult.Threw -> outcome = DumpOutcome.THREW
            BoundedResult.TimedOut -> outcome = DumpOutcome.TIMED_OUT
            BoundedResult.Busy -> outcome = DumpOutcome.BUSY
        }
        val owners = text?.let { VoipNormalModePolicy.parseOwners(it) }
        return Result(owners, Source.Dump(why), binderThrew = outcome == DumpOutcome.THREW, rememberUnread = remember, dump = outcome)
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
        Arg.line(SafeLine.of(if (reason == VoipNormalModePolicy.PullReason.HOST_BACK) VoipLines.DET_PULL_HOST_BACK else VoipJudgeLines.DET_PULL_SIGNAL)),
        Arg.ms(waitedMs),
    )

    /** A signal pull was deferred to the next token. */
    fun budgetSpentLine(waitMs: Long): SafeLine = SafeLine.of(VoipJudgeLines.DET_SIG_BUDGET_SPENT, Arg.ms(waitMs))

    /** A signal pull, or the dump of a judge that started, was deferred to the dump floor. */
    fun dumpFloorLine(waitMs: Long): SafeLine = SafeLine.of(VoipJudgeLines.DET_SIG_DUMP_FLOOR, Arg.ms(waitMs))

    /** A first judge's dump waits for the floor: the early dumps of this hour are spent (I3). */
    fun freeDumpCapLine(waitMs: Long): SafeLine = SafeLine.of(VoipJudgeLines.DET_SIG_FREE_DUMP_CAP, Arg.ms(waitMs))

    /** A call-voice player's state word is not one we know: it is counted as playing (I6). Only its length is said. */
    fun unknownStateLine(length: Int): SafeLine = SafeLine.of(VoipJudgeLines.DET_SIG_UNKNOWN_STATE, Arg.count(length))

    /** The host could not read Telecom's cheap "is a call up" answer, so it read the full Telecom dump (D1). */
    fun telGateUnreadLine(tries: Int): SafeLine = SafeLine.of(VoipJudgeLines.DET_TEL_GATE_UNREAD, Arg.count(tries))

    /** [line] carries the count of the judge's lines the gates kept back since the last one written (I8). */
    fun withUnsaid(line: SafeLine, unsaid: Int): SafeLine =
        if (unsaid <= 0) line else SafeLine.of(VoipJudgeLines.DET_JUDGE_LINES_UNSAID, Arg.line(line), Arg.count(unsaid))

    /** An answer was read while the call audio changed, so it was judged but not remembered. */
    fun unstableLine(tries: Int): SafeLine = SafeLine.of(VoipJudgeLines.DET_SIG_UNSTABLE, Arg.count(tries))

    /** New call audio re-opened a candidate that had been judged final. */
    fun reopenFinalLine(): SafeLine = SafeLine.of(VoipJudgeLines.DET_SIG_REOPEN_FINAL)

    /** The recorder host did not answer the dump (cap passed, or an earlier one is still running). */
    fun hostHungLine(): SafeLine = SafeLine.of(VoipJudgeLines.DET_HOST_HUNG)

    /** A lookup's answer was dropped because its candidate ended. */
    fun staleDropLine(tries: Int): SafeLine = SafeLine.of(VoipJudgeLines.DET_STALE_DROP, Arg.count(tries))

    /** Call-voice players whose text has no readable id: the signal watches their count only. */
    fun unparsedLine(players: Int): SafeLine = SafeLine.of(VoipJudgeLines.DET_SIG_UNPARSED, Arg.count(players))

    /** The slow phase's "still checking" line: how many checks, the last verdict or failure, the kind of judge and the wait after it. */
    fun slowLine(tries: Int, why: SafeLine, kind: VoipNormalModePolicy.LookupKind, delayMs: Long): SafeLine = SafeLine.of(
        VoipLines.DET_JUDGE_SLOW, Arg.count(tries), Arg.line(why),
        Arg.line(SafeLine.of(when (kind) {
            VoipNormalModePolicy.LookupKind.LIVE -> VoipJudgeLines.DET_KIND_LIVE
            VoipNormalModePolicy.LookupKind.DUMP -> VoipJudgeLines.DET_KIND_DUMP
            VoipNormalModePolicy.LookupKind.DUMP_NO_ANSWER -> VoipJudgeLines.DET_KIND_DUMP_NO_ANSWER
            VoipNormalModePolicy.LookupKind.BINDER_THREW -> VoipJudgeLines.DET_KIND_BINDER_THREW
            VoipNormalModePolicy.LookupKind.NONE -> VoipJudgeLines.DET_KIND_NONE
        })),
        Arg.ms(delayMs),
    )

    private fun whyWord(why: VoipLiveOwners.Why): VoipLines = when (why) {
        VoipLiveOwners.Why.UNKNOWN_ANSWER -> VoipLines.DET_SRC_WHY_UNKNOWN_ANSWER
        VoipLiveOwners.Why.PLAYERS_UNREAD -> VoipLines.DET_SRC_WHY_PLAYERS_UNREAD
        VoipLiveOwners.Why.RECORDING_UNREAD -> VoipLines.DET_SRC_WHY_RECORDING_UNREAD
        VoipLiveOwners.Why.BOTH_UNREAD -> VoipLines.DET_SRC_WHY_BOTH_UNREAD
        VoipLiveOwners.Why.NOT_ANSWERED -> VoipLines.DET_SRC_WHY_NOT_ANSWERED
    }

    /**
     * I9: MAX_STUCK_DUMPS dump threads are stuck, and none of them is on [slot]: no thread is started. Kept below [read] so the bounded dump
     * call stays the first use of its name in this file (the pacing guard reads it there).
     */
    private fun dumpSlotsFull(slot: String?): Boolean =
        BoundedCall.runningCount(BoundedName.JUDGE_DUMP) >= MAX_STUCK_DUMPS && !BoundedCall.isRunning(BoundedName.JUDGE_DUMP, slot)
}
