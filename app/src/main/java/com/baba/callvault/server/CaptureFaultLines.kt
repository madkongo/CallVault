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

    /** The longest stretch of consecutive reads that gave no audio (errors and empties together). */
    var longestRun = 0L
        private set

    private var run = 0L

    /** The longest run of failed reads in ms, first failed read to last (BabApps #432: judged against the call's length). */
    var longestRunMs = 0L
        private set

    private var runStartMs = 0L

    /** Feeds one read result. True exactly once, on the first error, so the caller can log it without flooding. */
    fun onRead(read: Int, nowMs: Long = System.nanoTime() / 1_000_000L): Boolean {
        if (read > 0) {
            run = 0L
            return false
        }
        run++
        if (run == 1L) runStartMs = nowMs
        if (run > longestRun) longestRun = run
        if (nowMs - runStartMs > longestRunMs) longestRunMs = nowMs - runStartMs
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

    /** The line for the capture health, or null when the capture read cleanly (the normal case on every phone we have). */
    fun summary(): String? {
        if (errors == 0L && empties < EMPTY_READS_WORTH_SAYING) return null
        return buildString {
            append("readErrors=").append(errors)
            firstCode?.let { append(" firstCode=").append(it).append('(').append(CaptureFaultLines.codeName(it)).append(')') }
            append(" longestRun=").append(longestRun)
            append(" longestRunMs=").append(longestRunMs)
            if (empties > 0L) append(" emptyReads=").append(empties)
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

/** The one-line accounts of a capture that ended badly, shared by the direct and the app-call paths. */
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
