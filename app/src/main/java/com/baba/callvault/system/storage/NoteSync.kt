/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.AppLogger
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The deferred fsync of a note written non-durably on a call path (G16 §2.2, H2 and r3 N8).
 *
 * The inline write is already atomic against a kill (temp + rename). This adds the power-loss half later, on one lazily started
 * daemon thread, so no call-start, stop or mic-heal path ever waits on a disk flush. At most [MAX_PENDING] requests wait; one more is
 * dropped with a debug line (the note is still atomic). A failure is a debug line only, for the same reason.
 *
 * The call-start notes are synced [START_DELAY_MS] later, so the flush never competes with the capture starting (📐 the start of
 * capture takes well under this on every phone measured in the field logs; a later sync is only a later power-loss guarantee).
 */
object NoteSync {

    private const val TAG = "CV:NoteSync"

    /** The bounded queue of the design (§2.2). */
    const val MAX_PENDING = 64

    /** How long after a call-start note its fsync runs. */
    const val START_DELAY_MS = 3_000L

    private val pending = AtomicInteger(0)

    private val executor: ScheduledThreadPoolExecutor by lazy {
        ScheduledThreadPoolExecutor(1) { r -> Thread(r, "cv-note-sync").apply { isDaemon = true } }.apply {
            removeOnCancelPolicy = true
        }
    }

    /** Test hook: replaces the executor (run inline, or count); null is the real thread. */
    @Volatile internal var runForTest: ((delayMs: Long, task: () -> Unit) -> Unit)? = null

    /** Test hook: counts the deferred fsyncs. */
    @Volatile internal var onSyncForTest: ((File) -> Unit)? = null

    /** Queues the fsync of [noteFile] after [delayMs]. Never blocks and never throws. Returns false when the request was dropped. */
    fun later(noteFile: File, delayMs: Long = 0L): Boolean {
        if (pending.incrementAndGet() > MAX_PENDING) {
            pending.decrementAndGet()
            AppLogger.d(TAG, "Sync queue full; ${noteFile.name} stays atomic, synced by a later write")
            return false
        }
        val task = {
            try {
                sync(noteFile)
            } finally {
                pending.decrementAndGet()
            }
        }
        return runCatching {
            val hook = runForTest
            if (hook != null) hook(delayMs, task) else executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
            true
        }.getOrElse {
            pending.decrementAndGet()
            AppLogger.d(TAG, "Could not queue the sync of ${noteFile.name}: ${it.javaClass.simpleName}")
            false
        }
    }

    private fun sync(noteFile: File) {
        runCatching {
            onSyncForTest?.invoke(noteFile)
            // A note published and removed meanwhile throws FileNotFoundException: a debug line, nothing to keep.
            RandomAccessFile(noteFile, "r").use { it.fd.sync() }
        }.onFailure { AppLogger.d(TAG, "Deferred sync of ${noteFile.name} failed: ${it.javaClass.simpleName}") }
    }

    internal fun pendingForTest(): Int = pending.get()
}
