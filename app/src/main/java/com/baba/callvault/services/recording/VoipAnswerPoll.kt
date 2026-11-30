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
import com.baba.callvault.utils.safelog.SafeLine

/**
 * One answer-hold poll with a real deadline (G03 design §5.2, N2-060). The poll is a binder call into the recorder: it used to
 * block the hold loop for as long as the recorder took, and a slow or hung recorder kept a ringing call held with nobody
 * watching the ring listener.
 *
 * What each outcome MEANS to the loop:
 *  - [Result.Done] with an answer: the recorder said it, [VoipAnswerHold.decide] judges it as before.
 *  - [Result.Done] with null: the recorder has no answer to give (an older host, or no recorder): as before.
 *  - [Result.Unknown]: the poll timed out, found an earlier poll still in the binder, or threw. UNKNOWN is never "still
 *    ringing": the loop releases the hold (recording from now loses nothing, a hold on a blind poll can eat an answered call).
 */
object VoipAnswerPoll {

    /** The cap on one poll. Measured polls take tens of ms; a poll over this is a recorder that is not answering. */
    const val POLL_CAP_MS = 1_500L

    enum class UnknownKind { TIMED_OUT, BUSY, THREW }

    sealed class Result {
        abstract val ms: Long

        /** The recorder answered ([answered] null = it has no answer to give). */
        data class Done(val answered: Int?, override val ms: Long) : Result()

        /** No answer could be had: see [UnknownKind]. */
        data class Unknown(val kind: UnknownKind, override val ms: Long) : Result()
    }

    /**
     * Runs [ask] under [BoundedName.VOIP_ANSWER_POLL], one in flight, at most [capMs]. [nowMs] is a monotonic clock; the poll's own
     * duration is carried so the loop can report the longest one.
     */
    fun bounded(
        capMs: Long = POLL_CAP_MS,
        nowMs: () -> Long = android.os.SystemClock::elapsedRealtime,
        log: (SafeLine) -> Unit = {},
        ask: () -> Int?,
    ): Result {
        val begun = nowMs()
        val outcome = BoundedCall.run(BoundedName.VOIP_ANSWER_POLL, capMs, log = log) { ask() }
        val took = (nowMs() - begun).coerceAtLeast(0L)
        return when (outcome) {
            is BoundedResult.Done -> Result.Done(outcome.value, took)
            BoundedResult.NoValue -> Result.Done(null, took)
            BoundedResult.TimedOut -> Result.Unknown(UnknownKind.TIMED_OUT, took)
            BoundedResult.Busy -> Result.Unknown(UnknownKind.BUSY, took)
            is BoundedResult.Threw -> Result.Unknown(UnknownKind.THREW, took)
        }
    }
}
