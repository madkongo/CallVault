/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.server.RecorderServerLauncher
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * W3-G06 §2.9: what a FAST call bring-up skipped (the launcher's 1.5 s USB-default refresh and the WD release), done after the start
 * on one process-wide thread (`cv-bringup-after`), coalesced: a request while one is queued or running is folded into it.
 *
 * The job waits for the heavy ADB lock at most [LOCK_WAIT_MS]; a busy lock skips with a line, and the next non-call bring-up does
 * the same work. The WD release follows the normal rules (`releaseWirelessDebugging`: only a switch we set, only when adbd stays up).
 * Writes no switch of its own (Q13).
 */
object PostStartWork {

    const val LOCK_WAIT_MS = 10_000L

    private val pending = AtomicBoolean(false)

    /** Test hook: runs the job on the caller instead of the worker. */
    @Volatile
    internal var runInline = false

    @Volatile
    private var worker: Thread? = null

    private val queue = java.util.concurrent.LinkedBlockingQueue<Context>()

    fun schedule(context: Context) {
        if (!pending.compareAndSet(false, true)) {
            AppLogger.i(TAG, "post-start work already queued; folded into it")
            return
        }
        val app = context.applicationContext ?: context
        if (runInline) {
            run(app)
            return
        }
        queue.offer(app)
        ensureWorker()
    }

    @Synchronized
    private fun ensureWorker() {
        if (worker?.isAlive == true) return
        worker = Thread {
            while (true) {
                val ctx = runCatching { queue.poll(WORKER_IDLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
                if (ctx == null) {
                    synchronized(this) { if (queue.isEmpty()) { worker = null; return@Thread } }
                    continue
                }
                run(ctx)
            }
        }.apply { isDaemon = true; name = "cv-bringup-after" }.also { it.start() }
    }

    internal fun run(context: Context) {
        try {
            val began = android.os.SystemClock.elapsedRealtime()
            val deadline = began + LOCK_WAIT_MS
            AdbShell.heavyAdbLock.withLockWaiting(
                "post-start work",
                stop = { android.os.SystemClock.elapsedRealtime() >= deadline },
                onBusy = { holder ->
                    com.baba.callvault.integrations.adb.TransportTimeline.event(
                        context, "post-start work skipped: the heavy ADB lock stayed busy (${holder ?: "unknown holder"}); the next bring-up does it",
                    )
                },
            ) {
                AdbShell.asAdbUser(context, "post-start work") {
                    RecorderServerLauncher.applyWdPolicyAfterStart(context)
                }
            }
        } catch (t: Throwable) {
            AppLogger.w(TAG, "post-start work failed: ${t.javaClass.simpleName}")
        } finally {
            pending.set(false)
        }
    }

    private const val WORKER_IDLE_MS = 30_000L
    private const val TAG = "CV:PostStartWork"
}
