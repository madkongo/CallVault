/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * What [HandoffReceiver] does when the capture drain ends while the call is still up.
 *
 * Pure, so the decision and the line it leaves in the always-on timeline are tested without a phone.
 *
 * Why it matters: when the drain ends early and no replacement capture comes, the recording is over, but the held
 * track used to stay started until the end of the call — and its microphone app-op with it (Pixel 8, Android 17: a
 * recording that ended after 3 s left the shell's RECORD_AUDIO running). Every outcome that ends the recording must
 * stop the held track at once; only [REBUILD] and [STOP_REQUESTED] leave that to the code that already handles them.
 */
object HandoffEarlyEnd {

    enum class Outcome(val label: String, val endsRecording: Boolean) {
        /** Ask the daemon for a replacement capture. */
        REBUILD("rebuild", false),

        /** The user's stop landed between drains: a normal end, torn down by the normal path. */
        STOP_REQUESTED("stop requested", false),

        /** The drain call itself threw, or the rebuild budget is spent: the recording ends here. */
        BUDGET_SPENT("no rebuild (budget spent or drain threw)", true),

        /** A rebuild was asked for and no replacement arrived. */
        REBUILD_FAILED("rebuild failed", true),
    }

    /**
     * What to do with a drain that ended abnormally. [drainThrew] is true when the native call produced no exit code.
     *
     * BabApps #432 (N2-148): a reader that is gone (PIPE_BROKEN, or the encoder thread no longer alive) or stuck (STAGE_FULL)
     * cannot be fed by a new capture, so it ends the recording at once as REBUILD_FAILED instead of spending the rebuilds.
     */
    fun decide(
        drainThrew: Boolean, rearms: Int, maxRearms: Int, stopRequested: Boolean,
        exit: AudioHandoffNative.DrainExit? = null, encoderAlive: Boolean = true,
    ): Outcome = when {
        // A stop that is already pending wins over everything: the call is over, so this is not an early end (review C33).
        stopRequested -> Outcome.STOP_REQUESTED
        !encoderAlive || exit == AudioHandoffNative.DrainExit.PIPE_BROKEN || exit == AudioHandoffNative.DrainExit.STAGE_FULL ->
            Outcome.REBUILD_FAILED
        drainThrew || rearms >= maxRearms -> Outcome.BUDGET_SPENT
        else -> Outcome.REBUILD
    }

    /**
     * How many times one recording may rebuild its capture before the recording ends. Five, with [REARM_BACKOFF_MS] before
     * each: on a OnePlus (CPH2653, Android 16) the platform took the capture away four times in about a second right after
     * answer, and three immediate rebuilds were spent before the audio route had settled (BabApps item 104).
     */
    const val MAX_REARMS = 5

    /** The pause before each rebuild, so the audio route that invalidated the capture can settle. */
    const val REARM_BACKOFF_MS = 400L

    /**
     * The pause before a rebuild: only inside a burst (review M4). The first rebuild after a healthy segment (the
     * rebuilds given back, a segment that ran at least [HEALTHY_SEGMENT_MS]) is immediate, so an ordinary route change
     * costs no audio; a rebuild that follows another one, or a capture that died quickly, waits [REARM_BACKOFF_MS] so
     * the route that invalidated it can settle. [rearmsSoFar] is the count after [rearmsAfterSegment].
     */
    fun backoffBeforeRebuildMs(rearmsSoFar: Int, segmentMs: Long): Long =
        if (rearmsSoFar > 0 || segmentMs < HEALTHY_SEGMENT_MS) REARM_BACKOFF_MS else 0L

    /** A segment that ran at least this long before dying counts as healthy; see [rearmsAfterSegment]. */
    const val HEALTHY_SEGMENT_MS = 30_000L

    /**
     * The rebuilds still counted against the budget after a segment that ended abnormally (review C116).
     *
     * The budget exists to stop a track that dies the instant it is created from spinning, so it counts consecutive quick
     * failures, not rebuilds over a whole call: a segment that ran for [HEALTHY_SEGMENT_MS] or more before the platform took
     * it gives them all back. Otherwise the fourth route change of a long call ended the recording for good.
     */
    fun rearmsAfterSegment(rearms: Int, segmentElapsedMs: Long): Int =
        if (segmentElapsedMs >= HEALTHY_SEGMENT_MS) 0 else rearms

    /** The always-on timeline line: why it ended, whether the rebuild worked, how far into the capture, and the stop result. */
    fun timelineLine(exitLabel: String, outcome: Outcome, rearms: Int, maxRearms: Int, elapsedMs: Long, stopAccepted: Boolean?): String =
        "handoff capture ended early: exit=$exitLabel outcome=${outcome.label} rebuilds=$rearms/$maxRearms " +
            "elapsed=${"%.1f".format(elapsedMs / 1000f)}s heldTrackStop=" +
            when (stopAccepted) {
                true -> "accepted"
                false -> "refused"
                null -> "none held"
            }

    /** [timelineLine] as a typed line: the exit and the outcome are closed codes, the rest are numbers. */
    fun timelineSafeLine(exit: AudioHandoffNative.DrainExit, outcome: Outcome, rearms: Int, maxRearms: Int, elapsedMs: Long, stopAccepted: Boolean?): SafeLine =
        SafeLine.of(
            MiscLines.HO_ENDED_EARLY,
            Arg.code(exit), Arg.code(outcome), Arg.count(rearms), Arg.count(maxRearms), Arg.dec(elapsedMs / 1000.0, 1),
            Arg.line(
                SafeLine.of(
                    when (stopAccepted) {
                        true -> MiscLines.HO_STOP_ACCEPTED
                        false -> MiscLines.HO_STOP_REFUSED
                        null -> MiscLines.HO_STOP_NONE
                    },
                ),
            ),
        )
}
