/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Counts the reads of one capture loop that returned nothing useful, so a capture that stopped getting audio says so
 * (review C38). Pure bookkeeping: it never sleeps, never decides to stop, never changes what the loop does. The loop
 * it watches was silent about every failed read before this existed.
 *
 * One reader thread owns one tally; it is not thread-safe on purpose.
 */
internal class ReadFaultTally {

    /** Reads that returned a negative `AudioRecord` error code. */
    var errors = 0L
        private set

    /** Reads that returned zero bytes. A blocking read should not, so a long run of them is worth saying. */
    var empties = 0L
        private set

    /** The first error code seen; null while there has been none. */
    var firstCode: Int? = null
        private set

    // The run of failed reads in progress (BabApps #569): its reads, when it started and the last time it was known to still be going.
    private var runReads = 0L
    private var runStartMs = 0L
    private var runLastMs = 0L

    // The longest run that audio ended without anyone closing it as recovered (the old meaning, kept for the paths that never recover: VoIP).
    private var closedMaxReads = 0L
    private var closedMaxMs = 0L

    /** Time in runs the capture came back from (a reopen, a probe, audio resuming on the same record): not lost for the verdict. */
    var recoveredMs = 0L
        private set

    /** True while a run of failed reads is open. */
    val hasOpenRun: Boolean get() = runReads > 0L

    /** How long the open run has lasted, to the last time it was extended; 0 when none is open. */
    val openRunMs: Long get() = if (runReads > 0L) (runLastMs - runStartMs).coerceAtLeast(0L) else 0L

    /**
     * The longest stretch of consecutive reads that gave no audio (errors and empties together) that was NOT closed as recovered, counting the
     * open run. Computed from the closed runs and the open one, not from a running maximum: a run the capture recovered from must not be in it.
     */
    val longestRun: Long get() = maxOf(closedMaxReads, runReads)

    /** The longest run of failed reads that never recovered, in ms, first failed read to the last time it was known to go on (BabApps #432: judged against the call's length). */
    val longestRunMs: Long get() = maxOf(closedMaxMs, openRunMs)

    /** Feeds one read result. True exactly once, on the first error, so the caller can log it without flooding. */
    fun onRead(read: Int, nowMs: Long = System.nanoTime() / 1_000_000L): Boolean {
        if (read > 0) {
            closeRun(recovered = false, nowMs)
            return false
        }
        if (runReads == 0L) runStartMs = nowMs
        runReads++
        runLastMs = nowMs
        if (read == 0) {
            empties++
            return false
        }
        errors++
        if (firstCode == null) {
            firstCode = read
            return true
        }
        return false
    }

    /** The open run is known to be still going at [nowMs] (a tick while the record is dead). A time that is not later changes nothing. */
    fun noteNoAudio(nowMs: Long) {
        if (runReads > 0L && nowMs > runLastMs) runLastMs = nowMs
    }

    /** The capture came back at [nowMs]: the open run moves into [recoveredMs] and does not count toward [longestRunMs]. */
    fun closeRunRecovered(nowMs: Long) {
        if (runReads == 0L) return
        closeRun(recovered = true, nowMs)
    }

    // A run that audio ended whose fill is still being decided (a gap ticket is out): neither recovered nor lost yet.
    private var pendingMs = -1L
    private var pendingReads = 0L

    /** Audio ended the open run, but whether it is filled is not known yet: it waits in a bucket that [settleFill] empties. */
    fun closeRunAwaitingFill(nowMs: Long) {
        if (runReads == 0L) return
        pendingMs = (maxOf(nowMs, runLastMs) - runStartMs).coerceAtLeast(0L)
        pendingReads = runReads
        runReads = 0L
    }

    /** The awaited fill was decided: [filled] moves the run into [recoveredMs], otherwise it is a lost run like any other. */
    fun settleFill(filled: Boolean) {
        if (pendingMs < 0L) return
        if (filled) recoveredMs += pendingMs else { closedMaxReads = maxOf(closedMaxReads, pendingReads); closedMaxMs = maxOf(closedMaxMs, pendingMs) }
        pendingMs = -1L
        pendingReads = 0L
    }

    private fun closeRun(recovered: Boolean, nowMs: Long) {
        if (runReads == 0L) return
        if (recovered) {
            recoveredMs += (maxOf(nowMs, runLastMs) - runStartMs).coerceAtLeast(0L)
        } else {
            closedMaxReads = maxOf(closedMaxReads, runReads)
            closedMaxMs = maxOf(closedMaxMs, (runLastMs - runStartMs).coerceAtLeast(0L))
        }
        runReads = 0L
    }

    /** The line for the capture health, or null when the capture read cleanly (the normal case on every phone we have). */
    fun summary(): String? {
        if (errors == 0L && empties < EMPTY_READS_WORTH_SAYING && recoveredMs == 0L) return null
        return buildString {
            append("readErrors=").append(errors)
            firstCode?.let { append(" firstCode=").append(it).append('(').append(CaptureFaultLines.codeName(it)).append(')') }
            append(" longestRun=").append(longestRun)
            append(" longestRunMs=").append(longestRunMs)
            if (empties > 0L) append(" emptyReads=").append(empties)
            if (recoveredMs > 0L) append(" recoveredMs=").append(recoveredMs)
        }
    }

    companion object {
        private val LONGEST_RUN_MS = Regex("""longestRunMs=(\d+)""")

        /** The longest fault run in ms that a recorder's capture diagnostics report; 0 when none, or an older recorder's text. */
        fun longestRunMsIn(text: String?): Long =
            text?.let { LONGEST_RUN_MS.find(it) }?.groupValues?.get(1)?.toLongOrNull() ?: 0L

        /** A blocking read returning 0 now and then is not a fault; this many in one call is. */
        const val EMPTY_READS_WORTH_SAYING = 100L
    }
}

internal object CaptureFaultLines {

    /** `AudioRecord`'s own error constants, by value, so a report reads "DEAD_OBJECT" and not "-6". */
    fun codeName(code: Int): String = when (code) {
        -1 -> "ERROR"
        -2 -> "BAD_VALUE"
        -3 -> "INVALID_OPERATION"
        -6 -> "DEAD_OBJECT"
        else -> "code $code"
    }

    /** One side of an app call stopped reading: from here to the end of the call that side is silence in the file. */
    fun voipSideEnded(side: String, code: Int, atMillis: Long): String =
        "VoIP $side capture stopped reading (read=$code ${codeName(code)}) at ${atMillis}ms; the rest of the call has no $side audio"

    /** The encode or capture thread died with an exception; whatever was written before it is all the file has. */
    fun threadFailed(what: String, reason: String?): String =
        "$what$THREAD_FAILED_MARK ${reason?.takeIf { it.isNotBlank() } ?: "no message"}"

    /** The words [threadFailed] puts after what failed; the one place the call end looks for them ([threadDiedIn]). */
    internal const val THREAD_FAILED_MARK = " failed and the capture ended there:"

    /**
     * Whether the recorder's capture health says a read or encode thread died (BabApps #185, C38). No text (an older recorder, no
     * answer) is not a died thread: the call is then judged as before. Counted read faults and a side that stopped reading are
     * other lines and do not match. Only the session's own health part is read: the recovery summary after
     * [CaptureRecoveryLog.MARKER] is process-global and may hold an earlier call's fault line (review i7-b1 M1). The wording is pinned
     * in [THREAD_FAILED_MARK], used by the writer ([threadFailed]) and by this matcher, and by a test that fails if either drifts.
     */
    fun threadDiedIn(text: String?): Boolean = CaptureRecoveryLog.split(text).first?.contains(THREAD_FAILED_MARK) == true

    /** The encoder never produced its end-of-stream; the file was finalised without its tail. */
    fun eosTimedOut(budgetMillis: Long, eosQueued: Boolean): String =
        "encoder did not finish within ${budgetMillis}ms of end of stream (end-of-stream ${if (eosQueued) "queued" else "could not be queued"}); " +
            "the file was finalised without the codec's last frames"
}
