/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** W3-G06 §2.6 (M3): a waiter on the connect lock whose STOP fires leaves within a slice instead of waiting out the 60 s entry bound. */
class ConnectLockSliceTest {

    @Test
    fun `a stopped waiter leaves the entry wait and gets the busy answer`() {
        val stopped = AtomicBoolean(false)
        val lock = BoundedEntryLock(60_000L) { stopped.get() }
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread { lock.withLockOrElse({ Unit }) { held.countDown(); release.await(60, TimeUnit.SECONDS) } }
            .apply { isDaemon = true; start() }
        try {
            assertEquals(true, held.await(5, TimeUnit.SECONDS))
            val answer = AtomicReference<String?>(null)
            val waiter = Thread { answer.set(lock.withLockOrElse({ "busy" }) { "ran" }) }.apply { isDaemon = true; start() }
            stopped.set(true)
            waiter.join(30_000) // a hang bound only, not a timing assertion
            assertFalse("left the wait", waiter.isAlive)
            assertEquals("busy", answer.get())
        } finally {
            release.countDown()
            holder.join(5_000)
        }
    }

    @Test
    fun `an unstopped waiter still gets the lock when it frees`() {
        val lock = BoundedEntryLock(60_000L) { false }
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread { lock.withLockOrElse({ Unit }) { held.countDown(); release.await(60, TimeUnit.SECONDS) } }
            .apply { isDaemon = true; start() }
        assertEquals(true, held.await(5, TimeUnit.SECONDS))
        val answer = AtomicReference<String?>(null)
        val waiter = Thread { answer.set(lock.withLockOrElse({ "busy" }) { "ran" }) }.apply { isDaemon = true; start() }
        release.countDown()
        waiter.join(30_000)
        holder.join(5_000)
        assertEquals("ran", answer.get())
    }
}
