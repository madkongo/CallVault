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
 * The threads of an app call's accessibility work (BabApps #522 review): ONE for the list jobs and the call-app uid lookup ([post]) and ONE for the guard's
 * readings ([every]), so a slow list read or write (up to ~4 s) can never delay the guard's release of our near capture. The near feeder only reads cached
 * state and posts requests here, so a slow dumpsys can never stall the capture. Jobs never throw out of their thread.
 */
internal class A11yWorker {
    private fun newExec(name: String) = ScheduledThreadPoolExecutor(1) { r -> Thread(r, name).apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
    private val exec = newExec(THREAD)
    private val guardExec = newExec(GUARD_THREAD)

    /** Runs [job] after [delayMs]; false when the worker is already shut down. */
    fun post(delayMs: Long, job: Runnable): Boolean = try {
        exec.schedule({ safely(job) }, delayMs, TimeUnit.MILLISECONDS); true
    } catch (e: RejectedExecutionException) { false }

    /** Runs [job] now and then every [periodMs] after it finishes, on the guard's own thread (never behind list jobs). */
    fun every(periodMs: Long, job: Runnable) {
        try { guardExec.scheduleWithFixedDelay({ safely(job) }, 0L, periodMs, TimeUnit.MILLISECONDS) } catch (e: RejectedExecutionException) { /* shut down */ }
    }

    fun shutdown() { guardExec.shutdownNow(); exec.shutdownNow() }

    private fun safely(job: Runnable) {
        try { job.run() } catch (t: Throwable) { AppLogger.w(TAG, "a11y worker job failed: ${t.javaClass.simpleName}") }
    }

    companion object {
        const val THREAD = "cv-a11y-worker"
        const val GUARD_THREAD = "cv-a11y-guard"
        private const val TAG = "CV:A11yWorker"
    }
}
