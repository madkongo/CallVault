/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

/**
 * Was the capture's end the call's end? (review C33, fix round 2)
 *
 * The track can drop at hang-up and the recorder refuse the re-arm before the call-ended event reaches the release, so
 * nothing says "stopping" yet. Reporting that as an early end would tell the user a finished call stopped early and count it
 * failed. So before an end is reported, the call state is asked and the event is given a bounded moment to arrive: it counts as
 * a normal end when a stop is requested or the call is seen over at any point in the wait.
 */
object HandoffCallEnd {
    enum class Verdict {
        /** A stop was requested or the call is over: a normal end. */
        CALL_ENDED,

        /** The call was still up for the whole wait: a real early end. */
        CALL_UP,

        /** The call state could not be read: reported as an early end, said so. */
        UNCERTAIN,
    }

    /**
     * Polls every [stepMs] for up to [waitMs]. [callUp] answers whether the phone call is still up (null: cannot tell); one
     * that throws counts as null. [sleep] is injectable so tests do not wait.
     */
    fun settle(
        callUp: (() -> Boolean?)?,
        stopRequested: () -> Boolean,
        waitMs: Long = DEFAULT_WAIT_MS,
        stepMs: Long = STEP_MS,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): Verdict {
        var waited = 0L
        var lastKnown: Boolean? = null
        while (true) {
            if (stopRequested()) return Verdict.CALL_ENDED
            val up = runCatching { callUp?.invoke() }.getOrNull()
            if (up == false) return Verdict.CALL_ENDED
            lastKnown = up
            if (waited >= waitMs) break
            sleep(stepMs)
            waited += stepMs
        }
        return if (lastKnown == true) Verdict.CALL_UP else Verdict.UNCERTAIN
    }

    const val DEFAULT_WAIT_MS = 2_000L
    const val STEP_MS = 200L
}
