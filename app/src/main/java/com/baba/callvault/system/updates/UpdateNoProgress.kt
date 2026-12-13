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
 * The cap is two bounds, whichever comes first: [MAX_RUNS] stalled runs in a row, or [MAX_STALL_MS] (24 h) since the first stalled run.
 * The job is queued with a linear back-off, and WorkManager's own run counter m (every run the job ever had, stalled or not, never
 * reset here) sets the delay: the wait after the run that is number m + j is 30 s * (m + j). So the count alone does not bound the time:
 * k stalled runs after m earlier runs have waited 30 * (k * m + k * (k + 1) / 2) s. With m = 0 the 70th stalled run ends after
 * 30 * (1 + ... + 69) = 20.7 h; with m = 50 the 42nd stalled run ends after 87,330 s = 24.3 h (the 70-run count would have been
 * 30 * (50 * 69 + 2,415) = 48.9 h, which is why the time bound exists). The count binds first only when m is 7 or less (at 7 both fall on the 70th run). So a job that never
 * progresses ends with the failure notice about 24 h after its first stalled run, plus at most one more back-off delay (WorkManager
 * never waits more than 5 h between runs). (📐 CALCULATED from the back-off arithmetic, never measured.)
 *
 * The time is the wall clock ([System.currentTimeMillis]) kept beside the count, from the first stalled run. A clock that jumps back
 * (the stored start is in the future) moves the start to now, so the count still bounds the job and the time bound never lengthens it.
 *
 * Every write is a [SharedPreferences.Editor.commit] on the worker's own thread and its result is checked: a write that is lost is told
 * to the caller ([RunVerdict]), because a count that cannot be kept would let a stalled job retry for ever.
 */
class UpdateNoProgress(
    private val context: Context,
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE),
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** What the worker does after a retry-later run. */
    enum class RunVerdict {
        /** Ask WorkManager for another run. */
        RETRY,
        /** Another run, but the count could not be saved (the bytes grew, so no harm is done: the next run counts from what was kept). */
        RETRY_UNSAVED,
        /** [MAX_RUNS] runs in a row without progress, or [MAX_STALL_MS] since the first of them: end with the notice. */
        GIVE_UP,
        /** The count of a stalled run could not be saved: it cannot be bounded, so the job ends with the notice. */
        WRITE_FAILED,
    }

    fun count(): Int = prefs.getInt(KEY_COUNT, 0)

    /** The size on disk at the end of the last run. */
    fun lastBytes(): Long = prefs.getLong(KEY_BYTES, 0L)

    /** Wall-clock time of the first run of the current stall, or 0 when no run is stalled. */
    fun stalledSince(): Long = prefs.getLong(KEY_SINCE, 0L)

    /** Judges one retry-later run that ended with [bytesNow] on disk, and keeps the new count. Does not reset on [RunVerdict.GIVE_UP]: the caller ends the job. */
    fun afterRun(bytesNow: Long): RunVerdict {
        if (bytesNow > lastBytes()) return if (write(0, bytesNow, 0L)) RunVerdict.RETRY else RunVerdict.RETRY_UNSAVED
        val time = now()
        val next = count() + 1
        val stored = stalledSince()
        // The first stalled run starts the clock; a stored start in the future (the clock went back) starts it again.
        val since = if (next == 1 || stored <= 0L || stored > time) time else stored
        if (next >= MAX_RUNS || time - since >= MAX_STALL_MS) return RunVerdict.GIVE_UP
        return if (write(next, bytesNow, since)) RunVerdict.RETRY else RunVerdict.WRITE_FAILED
    }

    /** Starts the count again (a fresh tap, or the end of the job). False when the write was lost. Drops the count of the old pauses file too. */
    fun reset(): Boolean {
        runCatching { context.applicationContext.deleteSharedPreferences(LEGACY_FILE) }
        return write(0, 0L, 0L)
    }

    private fun write(count: Int, bytes: Long, since: Long): Boolean =
        prefs.edit().putInt(KEY_COUNT, count).putLong(KEY_BYTES, bytes).putLong(KEY_SINCE, since).commit()

    companion object {
        /** Runs in a row without a byte more on disk before the job ends: see the arithmetic above (the time bound usually binds first). */
        const val MAX_RUNS = 70

        /** The longest a job may stall, from its first run without progress: 24 h. */
        const val MAX_STALL_MS = 24 * 60 * 60_000L
        private const val FILE = "update_no_progress"
        /** The file of the counter this one replaces ("pauses with no network"); its value is never read, only dropped. */
        private const val LEGACY_FILE = "update_offline_pauses"
        private const val KEY_COUNT = "count"
        private const val KEY_BYTES = "bytes"
        private const val KEY_SINCE = "since"
    }
}

/** Which counter an always-on line is about. */
enum class CounterKind { CHECK_FAILURES, NO_PROGRESS, RESET }
