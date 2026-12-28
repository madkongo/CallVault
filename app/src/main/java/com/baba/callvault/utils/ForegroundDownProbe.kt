/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import com.baba.callvault.utils.ForegroundPromotion.DeferCause
import kotlinx.coroutines.delay

/**
 * The DOWN probe (BabApps #576 redesign r8, §1 S5 and D6): proves that Android's record of WorkManager's foreground service holds no start
 * at all, so a START queued now has no STOP ahead of it. Run only under the promotion lock, when no run of ours can still send a STOP (S4).
 *
 * It sends WorkManager's own plain STOP, then reads the record ONLY after the send (r6 H3: no read made before the send is evidence):
 * - refused in the background: a refusal happens only when the record has no start requested (§8 F10). Unlisted and not restricted is
 *   DOWN; restricted is [Outcome.Restricted] (a background foreground start is dropped there anyway, §8 F11); listed waits as queued.
 * - queued and listed at once: a live record holds our STOP (AOSP sets it live inside the call, §8 F23b; any start brings a pending
 *   restart up, F13). Poll until it is unlisted: only a bring-down, which clears every pending start, removes it (F9). That is DOWN.
 * - queued and unlisted: an invisible record (a delayed start, a restart with no delay) or one already handled. A second probe, then
 *   poll for listed-then-unlisted. Never listed: DOWN_NOT_PROVEN. Listed at the end: STOP_NOT_HANDLED.
 * - not queued (null), SecurityException, any other throwable, or an unreadable read: PROBE_UNKNOWN.
 * A STOP behind a pending START is harmless (§8 F14, F23); only a STOP ahead of a START is the crash. Every wait ends at [deadline].
 */
internal object ForegroundDownProbe {

    sealed interface Outcome {
        object Down : Outcome
        object Restricted : Outcome
        class Defer(val cause: DeferCause) : Outcome
    }

    /** What one probe did: its outcome, how many STOPs were queued and when the first was sent, and a refusal if there was one. */
    class Report(val outcome: Outcome, val queued: Int, val refusal: Throwable?, val firstSentAtMs: Long)

    /** At most this many STOPs per attempt (Q13: chosen, not measured). */
    const val MAX_PROBES = 2

    /** Test seam: the probe count per attempt (T10 runs with 1). */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var maxProbes: Int = MAX_PROBES

    private class State {
        var queued = 0
        var refusal: Throwable? = null
        var firstSentAt = Long.MIN_VALUE

        /** The record was listed on a read made after one of our sends (D6: no read before a send counts). */
        var seen = false
    }

    /** Runs the probe; every wait ends at [deadline] (on [ForegroundPromotion.clock]). */
    suspend fun prove(context: Context, deadline: Long): Report = begin(context, deadline)()

    /** Serialize all STOP sends with START. Only a cleanup sweep can await the observations outside promotionLock. */
    fun begin(context: Context, deadline: Long): suspend () -> Report {
        val state = State()
        val observe = sendProbes(context, deadline, state)
        return { Report(observe(), state.queued, state.refusal, state.firstSentAt) }
    }

    private fun sendProbes(context: Context, deadline: Long, s: State): suspend () -> Outcome {
        repeat(maxProbes) {
            if (s.firstSentAt == Long.MIN_VALUE) s.firstSentAt = ForegroundPromotion.clock()
            when (val sent = ForegroundServiceStop.trySend(context)) {
                is ForegroundServiceStop.Sent.Unknown -> {
                    ForegroundServiceStop.tellProbeUnreadable(context, sent.failure)
                    return { Outcome.Defer(DeferCause.PROBE_UNKNOWN) }
                }
                is ForegroundServiceStop.Sent.Refused -> {
                    s.refusal = sent.failure
                    return { afterRefusal(context, deadline) }
                }
                ForegroundServiceStop.Sent.Queued -> {
                    s.queued++
                    val listed = ForegroundServiceStop.listed(context) ?: return { Outcome.Defer(DeferCause.PROBE_UNKNOWN) }
                    if (listed) return { untilGone(context, deadline) }
                }
            }
        }
        return { listedThenGone(context, deadline, s) }
    }

    private suspend fun afterRefusal(context: Context, deadline: Long): Outcome {
        val listed = ForegroundServiceStop.listed(context) ?: return Outcome.Defer(DeferCause.PROBE_UNKNOWN)
        if (listed) return untilGone(context, deadline)
        val restricted = ForegroundServiceStop.restricted(context) ?: return Outcome.Defer(DeferCause.PROBE_UNKNOWN)
        return if (restricted) Outcome.Restricted else Outcome.Down
    }

    /** The record was listed after our send: DOWN once it is unlisted. */
    private suspend fun untilGone(context: Context, deadline: Long): Outcome {
        while (true) {
            val left = deadline - ForegroundPromotion.clock()
            if (left <= 0L) return Outcome.Defer(DeferCause.STOP_NOT_HANDLED)
            delay(minOf(ForegroundPromotion.POLL_MS, left))
            val listed = ForegroundServiceStop.listed(context) ?: return Outcome.Defer(DeferCause.PROBE_UNKNOWN)
            if (!listed) return Outcome.Down
        }
    }

    /** Every probe read unlisted right after its send: DOWN only once the record is seen listed, then unlisted. */
    private suspend fun listedThenGone(context: Context, deadline: Long, s: State): Outcome {
        while (true) {
            val left = deadline - ForegroundPromotion.clock()
            if (left <= 0L) return Outcome.Defer(if (s.seen) DeferCause.STOP_NOT_HANDLED else DeferCause.DOWN_NOT_PROVEN)
            delay(minOf(ForegroundPromotion.POLL_MS, left))
            val listed = ForegroundServiceStop.listed(context) ?: return Outcome.Defer(DeferCause.PROBE_UNKNOWN)
            if (listed) s.seen = true else if (s.seen) return Outcome.Down
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        maxProbes = MAX_PROBES
    }
}
