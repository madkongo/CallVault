/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.storage

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager

/**
 * Puts a "daily at HH:mm" periodic job back on its chosen time when WorkManager has let it drift (review C152, N2-144).
 * WorkManager dates each next period from the END of the previous run, so the job slides later every day (start latency,
 * run time, retries) and shifts at DST. Shared by [SyncScheduler] and [RetentionScheduler].
 *
 * The request is replaced with CANCEL_AND_REENQUEUE, never UPDATE: UPDATE keeps the stored schedule and ignores the new
 * initial delay (measured 2026-08-04, see the notes in both schedulers). It only ever touches a request that is plainly
 * waiting: never one that is running, in backoff after a failure, or already due.
 */
object PeriodicReanchor {

    /** How far WorkManager's next run may sit from the chosen HH:mm before it is put back. */
    const val DRIFT_TOLERANCE_MS = 10 * 60_000L

    /**
     * True only when the stored request is a plain waiting one: ENQUEUED, no retry pending ([runAttemptCount] 0), its next
     * run still ahead of [nowMillis] (a run that is due but waiting for the network is never pushed out), and further than
     * [DRIFT_TOLERANCE_MS] from [anchorMillis]. The re-anchored run lands exactly on the anchor, never before it.
     */
    fun needsReanchor(state: WorkInfo.State, runAttemptCount: Int, nextScheduleMillis: Long, anchorMillis: Long, nowMillis: Long): Boolean =
        state == WorkInfo.State.ENQUEUED && runAttemptCount == 0 &&
            nextScheduleMillis != Long.MAX_VALUE && nextScheduleMillis > nowMillis &&
            kotlin.math.abs(nextScheduleMillis - anchorMillis) > DRIFT_TOLERANCE_MS

    /** What a re-anchor did: how far the request had drifted from the chosen time, and the wait to the chosen time, both in minutes. */
    data class Reanchored(val driftMin: Long, val nextInMin: Long)

    /**
     * Off the main thread: re-anchors the one request named [workName] if it drifted. [delayToAnchorMillis] is the wait until the
     * chosen time from now, [build] makes the same request again with that wait. Returns what it did, or null when nothing was drifted.
     */
    fun reanchor(
        workManager: WorkManager,
        info: WorkInfo,
        workName: String,
        delayToAnchorMillis: Long,
        now: Long = System.currentTimeMillis(),
        build: (delayMillis: Long) -> PeriodicWorkRequest,
    ): Reanchored? {
        if (!needsReanchor(info.state, info.runAttemptCount, info.nextScheduleTimeMillis, now + delayToAnchorMillis, now)) return null
        val driftMin = (info.nextScheduleTimeMillis - (now + delayToAnchorMillis)) / 60_000
        workManager.enqueueUniquePeriodicWork(workName, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, build(delayToAnchorMillis))
        return Reanchored(driftMin, delayToAnchorMillis / 60_000)
    }

    /** [reanchor], as the journal line (RetentionScheduler's form, until its batch moves it). Null when nothing was drifted. */
    fun reanchorIfDrifted(
        workManager: WorkManager,
        info: WorkInfo,
        workName: String,
        delayToAnchorMillis: Long,
        now: Long = System.currentTimeMillis(),
        build: (delayMillis: Long) -> PeriodicWorkRequest,
    ): String? = reanchor(workManager, info, workName, delayToAnchorMillis, now, build)?.let {
        "scheduler: next run was ${it.driftMin} min from the chosen time (WorkManager dates each period from the end of the last run) → re-anchored, next run in ${it.nextInMin} min"
    }
}
