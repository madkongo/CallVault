/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/** "Can our recorder be reached now?" (design W1-G04 §2.4): a bounded ping; a timeout, a hung earlier ping or a throw is a failed ping, logged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderReachTest {
    private val original = RecorderReach.pinger
    private val release = CountDownLatch(1)
    private val lines = mutableListOf<String>()

    @Before fun setUp() {
        BoundedCall.forgetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    @After fun tearDown() {
        release.countDown()
        RecorderReach.pinger = original
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        BoundedCall.forgetForTest()
    }

    private fun connect() {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        RecorderConnection.onBinderReceived(recorder)
    }

    @Test fun `no binder is not reachable, without a ping`() {
        var asked = false
        RecorderReach.pinger = { asked = true; true }
        assertEquals(RecorderReach.Ping.NO_BINDER, RecorderReach.ping { lines += it.render() })
        assertTrue("nothing to ping", !asked)
    }

    @Test fun `a binder that answers is reachable, one that does not is dead`() {
        connect()
        RecorderReach.pinger = { true }
        assertEquals(RecorderReach.Ping.ALIVE, RecorderReach.ping { lines += it.render() })
        RecorderReach.pinger = { false }
        assertEquals(RecorderReach.Ping.DEAD, RecorderReach.ping { lines += it.render() })
        assertTrue(lines.toString(), lines.any { it.contains("recorder ping: DEAD") })
    }

    @Test fun `a hung ping is a failed ping, and the next one is not stacked behind it`() {
        connect()
        // A binder call cannot be interrupted: the stand-in ignores the interrupt as pingBinder does, until the test ends.
        RecorderReach.pinger = {
            while (release.count > 0) { try { release.await() } catch (_: InterruptedException) { } }
            true
        }
        assertEquals(RecorderReach.Ping.TIMED_OUT, RecorderReach.ping { lines += it.render() })
        assertEquals("one ping in flight at most", RecorderReach.Ping.BUSY, RecorderReach.ping { lines += it.render() })
        assertTrue(lines.toString(), lines.any { it.contains("recorder ping: TIMED_OUT (no answer within ${RecorderReach.PING_CAP_MS} ms)") })
    }

    @Test fun `a ping that throws is a failed ping and is said`() {
        connect()
        RecorderReach.pinger = { throw android.os.DeadObjectException() }
        assertEquals(RecorderReach.Ping.FAILED, RecorderReach.ping { lines += it.render() })
        assertTrue(lines.toString(), lines.any { it.contains("threw") })
    }

    @Test fun `every ping result has its own name in the always-on line`() {
        assertEquals(RecorderReach.Ping.entries.size, RecorderReach.Ping.entries.map { it.name }.toSet().size)
        assertTrue(RecorderReach.Ping.entries.filter { !it.alive }.size == 5)
    }
}
