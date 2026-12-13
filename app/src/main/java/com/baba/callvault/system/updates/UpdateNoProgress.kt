/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import android.content.SharedPreferences

/**
 * The one counter of install-job runs that ended "try again later" without a byte more on disk (#563). Every run of the job is a new
 * worker object, so the count lives in its own small preferences file (like [UpdateCheckFailures]). It counts every retry-later outcome
 * ([InstallOutcome.retriesLater]: stopped, an older download still running, paused for no network) whether the job is Wi-Fi only or
 * may use mobile data, and starts again at 0 ONLY when the partial file on disk has grown since the last run, when the job ends, and at
 * a fresh tap. A run that makes progress (the system's 10-minute limit, a slow link) therefore never trips it.
 *
 * The cap [MAX_RUNS]: the job is queued with a linear back-off of 30 s times the run number, so n runs in a row without progress have
 * waited 30 * (1 + 2 + ... + n) s = 15 * n * (n + 1) s. For n = 70 that is 74,550 s = 20.7 h; the slack up to 24 h (3.3 h) is about
 * 2.8 min for each of the 70 runs, and a run that stalls ends in seconds (a stop, a no-network give-up). So a job that never
 * progresses ends with the failure notice inside a day, and its rate falls from 2 runs a minute at the start to one every 35 minutes at the end.
 * (Calculated from the back-off, never measured.)
 *
 * Every write is a [SharedPreferences.Editor.commit] on the worker's own thread and its result is checked: a write that is lost is told
 * to the caller ([RunVerdict]), because a count that cannot be kept would let a stalled job retry for ever.
 */
class UpdateNoProgress(
    private val context: Context,
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE),
) {
    /** What the worker does after a retry-later run. */
    enum class RunVerdict {
        /** Ask WorkManager for another run. */
        RETRY,
        /** Another run, but the count could not be saved (the bytes grew, so no harm is done: the next run counts from what was kept). */
        RETRY_UNSAVED,
        /** [MAX_RUNS] runs in a row without progress: end with the notice. */
        GIVE_UP,
        /** The count of a stalled run could not be saved: it cannot be bounded, so the job ends with the notice. */
        WRITE_FAILED,
    }

    fun count(): Int = prefs.getInt(KEY_COUNT, 0)

    /** The size on disk at the end of the last run. */
    fun lastBytes(): Long = prefs.getLong(KEY_BYTES, 0L)

    /** Judges one retry-later run that ended with [bytesNow] on disk, and keeps the new count. Does not reset on [RunVerdict.GIVE_UP]: the caller ends the job. */
    fun afterRun(bytesNow: Long): RunVerdict {
        if (bytesNow > lastBytes()) return if (write(0, bytesNow)) RunVerdict.RETRY else RunVerdict.RETRY_UNSAVED
        val next = count() + 1
        if (next >= MAX_RUNS) return RunVerdict.GIVE_UP
        return if (write(next, bytesNow)) RunVerdict.RETRY else RunVerdict.WRITE_FAILED
    }

    /** Starts the count again (a fresh tap, or the end of the job). False when the write was lost. Drops the count of the old pauses file too. */
    fun reset(): Boolean {
        runCatching { context.applicationContext.deleteSharedPreferences(LEGACY_FILE) }
        return write(0, 0L)
    }

    private fun write(count: Int, bytes: Long): Boolean = prefs.edit().putInt(KEY_COUNT, count).putLong(KEY_BYTES, bytes).commit()

    companion object {
        /** Runs in a row without a byte more on disk before the job ends: see the arithmetic above. */
        const val MAX_RUNS = 70
        private const val FILE = "update_no_progress"
        /** The file of the counter this one replaces ("pauses with no network"); its value is never read, only dropped. */
        private const val LEGACY_FILE = "update_offline_pauses"
        private const val KEY_COUNT = "count"
        private const val KEY_BYTES = "bytes"
    }
}

/** Which counter an always-on line is about. */
enum class CounterKind { CHECK_FAILURES, NO_PROGRESS, RESET }
