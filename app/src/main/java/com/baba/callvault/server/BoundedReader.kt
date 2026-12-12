/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One reader thread for blocking in-process reads, each waited for at most [capMs]. A read that does not finish is a FAILED READ (null), never a value. The queue holds
 * ONE waiting read and drops the oldest when a newer one arrives, so a hung provider cannot pile up one stale read per poll; the interrupt flag of a waiting caller is kept.
 */
internal class BoundedReader(private val capMs: Long, name: String = "cv-wd-read") {
    private val pool = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
        { r -> Thread(r, name).apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    /** [waitMs] overrides the reader's cap for this one read (a first, cold read may need longer than the steady state). */
    fun <T : Any> read(waitMs: Long = capMs, job: () -> T?): T? = try {
        pool.submit<T?> { job() }.get(waitMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt() // the caller's own cancellation still stands
        null
    } catch (t: Throwable) {
        null
    }
}
