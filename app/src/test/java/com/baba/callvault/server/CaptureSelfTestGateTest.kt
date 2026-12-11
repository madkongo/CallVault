/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** W3-G15 §4.2 + carry M2: the capture self-test runs only when the recorder knows nothing is going on. */
class CaptureSelfTestGateTest {

    @Before
    fun setUp() = CaptureSelfTestGate.forgetForTest()

    @After
    fun tearDown() = CaptureSelfTestGate.forgetForTest()

    @Test
    fun `an idle recorder in the normal audio mode may run it`() {
        assertNull(CaptureSelfTestGate.refusal(captureRunning = false, policyArmed = false, audioMode = 0))
    }

    @Test
    fun `a capture running refuses`() {
        assertEquals(CaptureSelfTestGate.Refusal.CAPTURE_RUNNING, CaptureSelfTestGate.refusal(true, false, 0))
    }

    @Test
    fun `an armed policy refuses, because a call may be about to start`() {
        assertEquals(CaptureSelfTestGate.Refusal.POLICY_ARMED, CaptureSelfTestGate.refusal(false, true, 0))
    }

    @Test
    fun `every call audio mode refuses`() {
        for (mode in listOf(1, 2, 3)) {
            assertEquals(CaptureSelfTestGate.Refusal.CALL_MODE, CaptureSelfTestGate.refusal(false, false, mode))
        }
    }

    @Test
    fun `an unreadable audio mode refuses`() {
        assertEquals(CaptureSelfTestGate.Refusal.MODE_UNKNOWN, CaptureSelfTestGate.refusal(false, false, null))
    }

    @Test
    fun `only one self-test runs at a time`() {
        assertTrue(CaptureSelfTestGate.tryEnter())
        assertFalse(CaptureSelfTestGate.tryEnter())
        CaptureSelfTestGate.leave()
        assertTrue(CaptureSelfTestGate.tryEnter())
    }

    @Test
    fun `a real arm during the run is noticed and lasts until the next run`() {
        assertTrue(CaptureSelfTestGate.tryEnter())
        assertFalse(CaptureSelfTestGate.realArmSeen())
        CaptureSelfTestGate.noteRealArm()
        assertTrue(CaptureSelfTestGate.realArmSeen())
        CaptureSelfTestGate.leave()
        assertTrue(CaptureSelfTestGate.tryEnter())
        assertFalse("a new run starts clean", CaptureSelfTestGate.realArmSeen())
    }

    @Test
    fun `the test disarms only a policy it armed itself`() {
        assertFalse(CaptureSelfTestGate.mayDisarm(armedHere = false, captureRunning = false))
        assertTrue(CaptureSelfTestGate.mayDisarm(armedHere = true, captureRunning = false))
    }

    @Test
    fun `the disarm is skipped when a capture is active`() {
        assertFalse(CaptureSelfTestGate.mayDisarm(armedHere = true, captureRunning = true))
    }

    @Test
    fun `the disarm is skipped when a real start was noted during the run`() {
        assertTrue(CaptureSelfTestGate.tryEnter())
        CaptureSelfTestGate.noteRealArm()
        assertFalse(CaptureSelfTestGate.mayDisarm(armedHere = true, captureRunning = false))
    }

    @Test
    fun `a real arm cannot fall between the self-test's check and its arm, the two steps never interleave`() {
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val testStep = Thread { CaptureSelfTestGate.armingStep { inside.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS); order += "test-done" } }
        testStep.start()
        assertTrue(inside.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val realStep = Thread { CaptureSelfTestGate.armingStep { order += "real" } }
        realStep.start()
        Thread.sleep(150) // the real arm is held back while the test is between its check and its arm
        assertEquals(emptyList<String>(), order.toList())
        release.countDown()
        testStep.join(5_000); realStep.join(5_000)
        assertEquals(listOf("test-done", "real"), order.toList())
    }
}
