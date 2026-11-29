/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The end-of-call work of every call, one call at a time, off the main thread (BabApps #279, W1-G02 §4c).
 *
 * The stop on the main thread only takes what needs no I/O (the marks, the call's own facts) and enqueues the rest. The work has two
 * phases: A, the capture is stopped and the recorder is free ([Job.captureStopped]); B, the file is finished and the call is
 * judged (the late finish, the call-log lookup, publish, catalogue, verdict, notices). A new start waits for A of the call before it,
 * bounded ([awaitCaptureStopped]), and never for B, so the next call's opening is not lost to the last call's saving.
 */
class CallFinishQueue {

    /** One call's finish. [captureStopped] opens when phase A is over, whether it went well or not. */
    class Job {
        internal val latch = CountDownLatch(1)

        /** Phase A is over: the recorder is free for the next capture. Idempotent. */
        fun markCaptureStopped() = latch.countDown()

        val isCaptureStopped: Boolean get() = latch.count == 0L
    }

    // One at a time, in the order queued: a lane of one on the shared IO pool, so no thread of our own is made.
    private val lane = Dispatchers.IO.limitedParallelism(1)

    @Volatile private var lastJob: Job? = null

    /**
     * Queues [work], run by [scope] (one that outlives the call: a process-lifetime one), behind the calls already waiting and returns its [Job]. Phase A's latch is opened in a `finally` here as well, so
     * a work that throws, or never says, cannot hold the next start for longer than its bound.
     */
    fun enqueue(scope: CoroutineScope, work: (Job) -> Unit): Job {
        val job = Job()
        lastJob = job
        scope.launch(lane) {
            try {
                work(job)
            } finally {
                job.markCaptureStopped()
            }
        }
        return job
    }

    /**
     * Waits up to [timeoutMs] for the capture of the last queued call to be stopped. Returns how it ended; a start that gets
     * [Wait.TIMED_OUT] goes on regardless (the recorder-session check then decides) and says so.
     */
    fun awaitCaptureStopped(timeoutMs: Long): Wait {
        val job = lastJob ?: return Wait.NOTHING_PENDING
        if (job.isCaptureStopped) return Wait.NOTHING_PENDING
        val opened = try {
            job.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return if (opened) Wait.WAITED else Wait.TIMED_OUT
    }

    enum class Wait { NOTHING_PENDING, WAITED, TIMED_OUT }

    companion object {
        /**
         * The one queue of the process. The service is destroyed and made again around calls, and a start in the new instance must still
         * wait for the capture the old instance's call was stopping; a queue per instance could not.
         */
        val shared: CallFinishQueue by lazy { CallFinishQueue() }
    }
}
