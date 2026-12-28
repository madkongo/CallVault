/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HandoverWakeLockTest {
    private val locks = HandoverWakeLock()
    private val id = UUID.randomUUID()
    private var releases = 0
    private fun reserve() = locks.reserve(id, "daily", setOf("tag"))
    private fun release() {
        assertFalse(Thread.holdsLock(ForegroundRegistry.joinLock))
        releases++
    }

    @Test fun cancelDuringAcquire() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val task = FutureTask {
            locks.acquire(reserve()) {
                assertFalse(Thread.holdsLock(ForegroundRegistry.joinLock))
                entered.countDown()
                check(resume.await(3, TimeUnit.SECONDS))
                ::release
            }
        }
        Thread(task).start()
        try {
            check(entered.await(3, TimeUnit.SECONDS))
            locks.detach { it.name == "daily" }.forEach { it() }
        } finally {
            resume.countDown()
        }
        task.get(4, TimeUnit.SECONDS)
        assertEquals(1, releases)
        assertEquals(0, locks.size())
    }

    @Test fun lateCompletionCannotReplaceNewOwner() {
        locks.acquire(reserve()) {
            locks.release(id)
            locks.acquire(reserve()) { ::release }
            ::release
        }
        assertEquals(1, releases)
        assertEquals(1, locks.size())
        locks.release(id)
        assertEquals(2, releases)
    }

    @Test fun normalReleaseOnce() {
        locks.acquire(reserve()) { ::release }
        assertEquals(0, releases)
        locks.release(id)
        locks.release(id)
        assertEquals(1, releases)
        assertEquals(0, locks.size())
    }

    @Test fun failedAcquisitionClearsReservation() {
        try {
            locks.acquire(reserve()) { error("unavailable") }
        } catch (_: IllegalStateException) {
            assertEquals(0, locks.size())
            return
        }
        error("missing acquisition failure")
    }
}
