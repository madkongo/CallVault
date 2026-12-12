/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Stop" for one APK download (BabApps #563). The worker's stop arrives on a WorkManager thread while the download is blocked
 * inside `read()` on another, and a coroutine cancel never reaches blocking I/O. [cancel] therefore does two things: it sets the
 * flag the download loop reads, and it disconnects whatever connection is open right now, so a blocked read or connect throws.
 * Every field is touched under [lock] or is a latch, so either thread may call anything.
 */
class DownloadCancel {
    private val lock = Any()
    private val latch = CountDownLatch(1)
    private var connection: HttpURLConnection? = null

    val isCancelled: Boolean get() = latch.count == 0L

    /**
     * Stops the download: flag first, then the open connection. Safe to call twice, and before any connection exists.
     * The disconnect runs on its own short-lived thread: a JDK HttpURLConnection's disconnect() waits for a read in progress, and the
     * caller (WorkManager's stop path) must never wait on a socket. Android's own implementation cancels the call at once, which is what
     * ends the blocked read there.
     */
    fun cancel() {
        val open = synchronized(lock) {
            latch.countDown()
            connection.also { connection = null }
        }
        dropAsync(open)
    }

    /** The download's current connection, or null when it has none. One that arrives after [cancel] is dropped at once. */
    internal fun attach(next: HttpURLConnection?) {
        val dropped = synchronized(lock) {
            if (latch.count == 0L) next else { connection = next; null }
        }
        dropAsync(dropped)
    }

    private fun dropAsync(open: HttpURLConnection?) {
        if (open == null) return
        Thread({ runCatching { open.disconnect() } }, "cv-download-abort").apply { isDaemon = true }.start()
    }

    /** A back-off that a stop cuts short. True when the stop came (the caller gives up), false after the full [ms]. */
    internal fun sleepUnlessCancelled(ms: Long): Boolean =
        try { latch.await(ms, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); true }
}

/**
 * Runs the blocking [block] on the IO pool with this [DownloadCancel] wired to the calling coroutine: when the coroutine is cancelled
 * (WorkManager's stop; `CoroutineWorker.onStopped` is final, so the cancel is the only signal), [DownloadCancel.cancel] is called from a
 * second pool thread while [block] is still blocked. A normal finish does not cancel (#563).
 */
internal suspend fun <T> DownloadCancel.whileBlocking(block: () -> T): T = withContext(Dispatchers.IO) {
    val finished = AtomicBoolean(false)
    coroutineScope {
        val watcher = launch {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) cancel()
            }
        }
        try {
            block()
        } finally {
            finished.set(true)
            watcher.cancel()
        }
    }
}
