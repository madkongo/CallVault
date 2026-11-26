/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.system.health.MicPrivacy

/** A Microphone-access read taken at the end of a call, and when it was taken. [state] is null when the read failed or was busy. */
data class TakenReading(val state: MicPrivacy.State?, val takenAtElapsedMs: Long)

/**
 * A Microphone-access read started AT the end of a call, in parallel, whose result joins the verdict later (BabApps #432, round 6).
 * Runs on one short-lived daemon thread (the read itself is bounded by MicPrivacy's own caps) and is never joined on main.
 * [await] returns null for "no reading": not finished in time, failed, cancelled. Never an "allowed". The time is when the read
 * RETURNED, which is when it was taken.
 */
class EndMicRead private constructor(private val task: java.util.concurrent.FutureTask<TakenReading>) {

    /** The reading, or null when it did not finish within [timeoutMs], threw, or was cancelled. */
    fun await(timeoutMs: Long): TakenReading? = try {
        task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (e: java.util.concurrent.TimeoutException) {
        task.cancel(true)
        null
    } catch (e: java.util.concurrent.ExecutionException) {
        null
    } catch (e: java.util.concurrent.CancellationException) {
        null
    }

    companion object {
        /** A reading taken later than this after the capture ended is not evidence about the call. */
        const val MAX_AGE_AFTER_END_MS = 3_000L

        fun start(read: () -> MicPrivacy.State?, now: () -> Long): EndMicRead {
            val task = java.util.concurrent.FutureTask { TakenReading(read(), now()) }
            Thread(task, "cv-end-mic-read").apply { isDaemon = true }.start()
            return EndMicRead(task)
        }

        /** One always-on line fragment (counts only): none, unreadable, ok or dropped, with the age after the capture end. */
        fun describe(taken: TakenReading?, endedAtElapsedMs: Long): String {
            if (taken == null) return "mic_read=none"
            val age = taken.takenAtElapsedMs - endedAtElapsedMs
            return when {
                taken.state == null || taken.state == MicPrivacy.State.UNKNOWN -> "mic_read=unreadable"
                age > MAX_AGE_AFTER_END_MS -> "mic_read=dropped(age_ms=$age)"
                else -> "mic_read=ok(age_ms=$age)"
            }
        }
    }
}
