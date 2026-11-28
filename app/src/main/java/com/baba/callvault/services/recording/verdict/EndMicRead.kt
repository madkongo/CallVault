/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.system.health.MicPrivacy

/** A Microphone-access read taken at the end of a call, and when it was taken. [state] is null when the read failed or was busy. */
data class TakenReading(val state: MicPrivacy.State?, val takenAtElapsedMs: Long)

/**
 * A Microphone-access read started AT the end of a call, in parallel, whose result joins the verdict later (BabApps #432, round 6).
 * It runs as a coroutine on the caller's own scope (the service's late-finish scope, the coordinator's IO launcher), so it adds no thread
 * and no scope of its own; the read itself is bounded by MicPrivacy's caps. It is never joined on main. [await] returns null for "no
 * reading": not finished in time, failed, cancelled. Never an "allowed". The time is when the read RETURNED, which is when it was taken.
 */
class EndMicRead private constructor() {
    @Volatile private var result: TakenReading? = null
    private val done = java.util.concurrent.CountDownLatch(1)
    @Volatile private var job: kotlinx.coroutines.Job? = null

    /** The reading, or null when it did not finish within [timeoutMs], threw, or was cancelled. */
    fun await(timeoutMs: Long): TakenReading? {
        val finished = try {
            done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) job?.cancel()
        return if (finished) result else null
    }

    companion object {
        /** A reading taken later than this after the capture ended is not evidence about the call. */
        const val MAX_AGE_AFTER_END_MS = 3_000L

        /** Starts [read] with [launcher] (a launch on the caller's scope). */
        fun start(
            launcher: (suspend kotlinx.coroutines.CoroutineScope.() -> Unit) -> kotlinx.coroutines.Job,
            read: () -> MicPrivacy.State?,
            now: () -> Long,
        ): EndMicRead {
            val r = EndMicRead()
            r.job = launcher {
                try {
                    r.result = TakenReading(read(), now())
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // A failed read is no reading: the result stays null.
                } finally {
                    r.done.countDown()
                }
            }
            return r
        }

        /** One always-on line fragment (counts only): none, unreadable, ok or dropped, with the age after the capture end. */
        fun describe(taken: TakenReading?, endedAtElapsedMs: Long): SafeLine {
            if (taken == null) return SafeLine.of(CallLines.MIC_READ_NONE)
            val age = taken.takenAtElapsedMs - endedAtElapsedMs
            return when {
                taken.state == null || taken.state == MicPrivacy.State.UNKNOWN -> SafeLine.of(CallLines.MIC_READ_UNREADABLE)
                age > MAX_AGE_AFTER_END_MS -> SafeLine.of(CallLines.MIC_READ_DROPPED, Arg.ms(age))
                else -> SafeLine.of(CallLines.MIC_READ_OK, Arg.ms(age))
            }
        }
    }
}
