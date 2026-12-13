/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.encoder

/**
 * The recorder's stop budget in one place (BabApps #432, #256).
 *
 * The session's stop waits [READ_JOIN_MS] for its reader, [READ_SETTLE_JOIN_MS] after release and [ENCODE_JOIN_MS] for its encoder, and the encoder's drain to EOS
 * runs at most [EOS_DRAIN_MS]. The recorder interrupts its worker only after [STOP_AWAIT_MS], which is longer than their sum,
 * so a slow but healthy stop is never cut short. The binder reply the app waits for (on its main thread, in release()) stays
 * at [REPLY_WAIT_MS], which it always was: a stop still running then answers "UNFINALISED" in its finish line, and the app
 * waits for the rest off the main thread.
 */
object StopBudget {
    const val READ_JOIN_MS = 2_000L
    const val READ_SETTLE_JOIN_MS = 1_000L
    const val ENCODE_JOIN_MS = 5_000L
    const val EOS_DRAIN_MS = 3_000L

    /** When the recorder gives up on its own stop and interrupts the worker: the sum above plus 1 s. */
    const val STOP_AWAIT_MS = READ_JOIN_MS + READ_SETTLE_JOIN_MS + ENCODE_JOIN_MS + EOS_DRAIN_MS + 1_000L

    /** How long the stopRecording binder call blocks its caller at most: unchanged from before #432. */
    const val REPLY_WAIT_MS = 6_000L
}

/**
 * When a stop that is still running has passed [budgetMs]. Checked on the recorder's binder entries (the app's late poll
 * reaches it every 500 ms), so no thread is started to watch it. Says "overdue" once per stop.
 */
class StopDeadline(private val budgetMs: Long) {
    private var startedAtMs = -1L
    private var generation = 0L

    /** A stop began; returns its generation, which a scheduled check carries (round 2, B1-4). */
    @Synchronized
    fun began(nowMs: Long): Long { startedAtMs = nowMs; generation++; return generation }

    /**
     * The scheduled check: interrupts only when stop [gen] is still the running one and has passed its budget, once. A check
     * scheduled for an earlier stop does nothing to a later one (or to the next start's job). TIMEOUT MEANING: the worker is
     * interrupted so a wedged teardown does not hold the next call; the file's own finish is still told by its finish line.
     */
    fun fireIfStill(gen: Long, nowMs: Long, interrupt: () -> Unit) {
        val fire = synchronized(this) {
            val due = gen == generation && startedAtMs >= 0L && nowMs - startedAtMs >= budgetMs
            if (due) startedAtMs = -1L
            due
        }
        if (fire) interrupt()
    }

    @Synchronized
    fun ended() { startedAtMs = -1L }

    @Synchronized
    fun overdue(nowMs: Long): Boolean {
        if (startedAtMs < 0L || nowMs - startedAtMs < budgetMs) return false
        startedAtMs = -1L
        return true
    }
}
