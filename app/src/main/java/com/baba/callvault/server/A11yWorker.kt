/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The ONE thread of an app call that does accessibility-list work, the call-app uid lookup and the guard's readings (BabApps #522 review): the near feeder
 * only reads cached state and posts requests here, so a slow dumpsys can never stall the capture. Jobs never throw out of the thread.
 */
internal class A11yWorker {
    private val exec = ScheduledThreadPoolExecutor(1) { r -> Thread(r, THREAD).apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }

    /** Runs [job] after [delayMs]; false when the worker is already shut down. */
    fun post(delayMs: Long, job: Runnable): Boolean = try {
        exec.schedule({ safely(job) }, delayMs, TimeUnit.MILLISECONDS); true
    } catch (e: RejectedExecutionException) { false }

    /** Runs [job] now and then every [periodMs] after it finishes. */
    fun every(periodMs: Long, job: Runnable) {
        try { exec.scheduleWithFixedDelay({ safely(job) }, 0L, periodMs, TimeUnit.MILLISECONDS) } catch (e: RejectedExecutionException) { /* shut down */ }
    }

    fun shutdown() { exec.shutdownNow() }

    private fun safely(job: Runnable) {
        try { job.run() } catch (t: Throwable) { AppLogger.w(TAG, "a11y worker job failed: ${t.javaClass.simpleName}") }
    }

    companion object {
        const val THREAD = "cv-a11y-worker"
        private const val TAG = "CV:A11yWorker"
    }
}
