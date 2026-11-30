/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.waveform

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Semaphore

/**
 * The one right to decode audio for a waveform, for the whole process (G11-C §4.1, N2-135).
 *
 * A draw reads a recording in windows of about six minutes, and two of them at once is the out-of-memory class of issue #63. So one
 * decode runs at a time, whoever asked:
 *  - a page the user opened [acquirePage]s it and waits (the wait ends when the page's work is cancelled);
 *  - a background draw only [tryAcquireBackground]s it and queues itself again when it is taken;
 *  - a background decode that holds it looks at [pageIsWaiting] between windows and steps aside when a page is waiting, so a
 *    page never sits behind a whole 45-minute call that nobody asked for.
 */
internal object WaveformDecodePermit {

    @Volatile private var permit = Semaphore(1)

    /** Page draws that are waiting now. A counter, taken down in `finally`, so a cancelled waiter never leaves background draws yielding for ever. */
    private val pagesWaiting = AtomicInteger(0)

    val pageIsWaiting: Boolean get() = pagesWaiting.get() > 0

    /** Waits for the right. Cancellable: a page that is left stops waiting. */
    suspend fun acquirePage() {
        val taken = permit
        pagesWaiting.incrementAndGet()
        try {
            taken.acquire()
        } finally {
            pagesWaiting.decrementAndGet()
        }
    }

    /** The right if it is free this moment, else false. Never waits. */
    fun tryAcquireBackground(): Boolean = permit.tryAcquire()

    fun release() {
        runCatching { permit.release() }
    }

    /** Test seam: every test JVM runs many "processes" (SharedStateReset). */
    fun forgetForTest() {
        permit = Semaphore(1)
        pagesWaiting.set(0)
    }
}
