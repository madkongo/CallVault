/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.CallHoldProbe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** G02-D3 r6 (R2-H1): the route's call-state read and the #416/#400 hold sampler's read never share a bounded slot, so a held normal call with the switch ON is still explained by the hold. */
class CallStateSlotCollisionTest {
    @Before fun setUp() { BoundedCall.forgetForTest(); mockkObject(RecorderConnection) }
    @After fun tearDown() { unmockkObject(RecorderConnection); BoundedCall.forgetForTest() }

    private val held = "mForegroundCallState=0\nmBackgroundCallState=2\nmRingingCallState=0\n"

    @Test(timeout = 60_000) fun `a wedged route read does not make the hold sampler's read Busy, and the held call is still read as held`() {
        val calls = AtomicInteger(); val inFirst = CountDownLatch(1); val release = CountDownLatch(1)
        val svc = mockk<IRecorderService>(relaxed = true)
        every { svc.asBinder() } returns mockk(relaxed = true) { every { isBinderAlive } returns true }
        every { svc.diagnosticDump("call_state", any()) } answers {
            if (calls.incrementAndGet() == 1) { inFirst.countDown(); release.await(30, TimeUnit.SECONDS) }
            held
        }
        every { RecorderConnection.service } returns svc
        val routeRead = Thread { CallCountability.read() }.apply { isDaemon = true; start() }
        assertTrue(inFirst.await(10, TimeUnit.SECONDS))
        assertTrue("the route's read holds its own slot", BoundedCall.isRunning(BoundedName.CALL_COUNT_READ))
        assertEquals("and not the sampler's", false, BoundedCall.isRunning(BoundedName.CALL_HOLD_READ))
        assertEquals("the hold sampler is not refused: a held call reads HELD, not unknown (no HOLD_UNKNOWN)", true, CallHoldProbe.isHeld())
        release.countDown(); routeRead.join(10_000)
    }
}
