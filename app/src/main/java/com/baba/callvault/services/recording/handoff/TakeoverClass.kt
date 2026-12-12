/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff


/** Why a capture's end was reached (design §2). */
enum class EndCause { REBUILD_REFUSED, REBUILD_LATE, REBUILD_THREW, BUDGET, CONVERT_OPEN, RELAY_NOT_DONE, PIPE_BROKEN, STAGE_FULL, ENCODER_DEAD, SEGMENT_END }

/** SOURCE: the capture itself went away, so a new one may take over. SINK: the reader or the file is the problem; a new capture would feed a broken sink. */
enum class EndClass { SOURCE, SINK }

/**
 * Which ends the takeover may take over (G02-D2, design §2, coordinator D-1). A sink failure (PIPE_BROKEN, STAGE_FULL, a dead
 * encoder, a conversion that did not finish) keeps today's loud end: a new capture would only feed a sink that cannot take it.
 * The cause is passed EXPLICITLY (r3 L1); nothing is inferred later from a label.
 */
object TakeoverClass {
    fun of(cause: EndCause): EndClass = when (cause) {
        EndCause.REBUILD_REFUSED, EndCause.REBUILD_LATE, EndCause.REBUILD_THREW, EndCause.BUDGET, EndCause.CONVERT_OPEN, EndCause.SEGMENT_END -> EndClass.SOURCE
        EndCause.RELAY_NOT_DONE, EndCause.PIPE_BROKEN, EndCause.STAGE_FULL, EndCause.ENCODER_DEAD -> EndClass.SINK
    }

    /**
     * The cause of an early end that [HandoffEarlyEnd.decide] ended, with the exit and whether the encoder was alive: the sink causes
     * are the ones decide() itself uses to skip the rebuilds (N2-148); everything else that ends here is a source end.
     */
    fun causeOfDecision(exit: AudioHandoffNative.DrainExit, encoderAlive: Boolean): EndCause = when {
        !encoderAlive -> EndCause.ENCODER_DEAD
        exit == AudioHandoffNative.DrainExit.PIPE_BROKEN -> EndCause.PIPE_BROKEN
        exit == AudioHandoffNative.DrainExit.STAGE_FULL -> EndCause.STAGE_FULL
        else -> EndCause.BUDGET
    }
}

/**
 * The per-call token the app sends with `takeOverCapture` (R5-M2): unique across app restarts, never 0. The time it was made (boot-clock
 * milliseconds, when the call's hooks are built) makes it differ between app processes in one boot and lets the recorder tell a late ask of an
 * earlier call (r2 Kotlin M3); a reboot restarts the recorder, so its memory goes with it. Nothing is written to disk.
 * The low 20 bits are a per-process counter that starts at 1, is masked so it can never spill into the time bits, and skips 0 (r6 N2).
 */
object TakeoverToken {
    private const val COUNTER_BITS = 20
    private const val COUNTER_MASK = (1L shl COUNTER_BITS) - 1
    private val counter = java.util.concurrent.atomic.AtomicLong(0L)

    /** The next token for this process. [createdElapsedMs] is `SystemClock.elapsedRealtime()` now: the recorder reads it back to tell a late ask of an earlier call (r2 Kotlin M3). */
    fun next(createdElapsedMs: Long): Long = make(createdElapsedMs, counter.incrementAndGet())

    internal fun make(startElapsedMs: Long, rawCounter: Long): Long {
        var c = rawCounter and COUNTER_MASK
        if (c == 0L) c = 1L
        val token = (startElapsedMs shl COUNTER_BITS) or c
        return if (token == 0L) 1L else token
    }
}
