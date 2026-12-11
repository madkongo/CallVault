/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The reader of the in-process settings reads (BabApps #454, G04-A round 8): one waiting read at most, a timeout is a failed read, the interrupt flag survives. */
class BoundedReaderTest {

    @Test
    fun `a read that finishes returns its value`() {
        assertEquals("1", BoundedReader(1000).read { "1" })
    }

    @Test
    fun `a read that does not finish in time is a failed read, never a value`() {
        val release = CountDownLatch(1)
        val r = BoundedReader(50)
        assertNull(r.read { release.await(5, TimeUnit.SECONDS); "late" })
        release.countDown()
    }

    @Test
    fun `a hung provider cannot pile up stale reads, at most one waits and the newest wins`() {
        val release = CountDownLatch(1)
        val ran = AtomicInteger(0)
        val r = BoundedReader(20)
        assertNull(r.read { release.await(5, TimeUnit.SECONDS); "hung" }) // the reader thread is now stuck
        repeat(10) { assertNull(r.read { ran.incrementAndGet(); "stale" }) } // ten polls behind the hung one
        release.countDown()
        Thread.sleep(300)
        assertTrue("only the newest waiting read ran, not ten stale ones (ran=${ran.get()})", ran.get() <= 1)
    }

    @Test
    fun `the interrupt flag of a caller that was interrupted while waiting is kept`() {
        val release = CountDownLatch(1)
        val r = BoundedReader(5000)
        Thread.currentThread().interrupt()
        assertNull(r.read { release.await(5, TimeUnit.SECONDS); "x" })
        assertTrue(Thread.interrupted()) // and clear it for the next test
        release.countDown()
    }

    @Test
    fun `a read may be given a longer wait than the reader's cap, for a cold first call`() {
        val r = BoundedReader(10)
        assertNull(r.read { Thread.sleep(150); "slow" })
        assertEquals("slow", BoundedReader(10).read(waitMs = 2_000) { Thread.sleep(150); "slow" })
    }

    @Test
    fun `the focus lookup waits longer until it has answered once`() {
        assertTrue(focusWaitMs(warm = false) > focusWaitMs(warm = true))
        assertEquals(RecorderWdWatchHost.FOCUS_CAP_MS, focusWaitMs(warm = true))
    }
}
