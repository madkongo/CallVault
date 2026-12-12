/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.os.IBinder
import com.baba.callvault.data.health.CapturedCompositeTrace
import com.baba.callvault.data.health.CapturedGaps
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-D3 round 4 (BabApps #393), the REAL engine: the token a direct-mode call carries to the recorder (one per call, never 0, 0 once released), and the recorder's composite records read
 * at a direct call's release (bounded, kept under this call's capture session, gaps handed to the details file's `callvault.gaps[]`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EngineRouteTokenAndTraceTest {
    @Before fun setUp() {
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
    }

    @After fun tearDown() = RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)

    private fun binder(): IBinder = mockk(relaxed = true) { every { pingBinder() } returns true; every { isBinderAlive } returns true }

    private fun recorder(b: IBinder, dump: String?): IRecorderService = mockk(relaxed = true) {
        every { asBinder() } returns b
        every { isRecording() } returns false
        every { captureDiagnostics() } returns ""
        every { diagnosticDump("composite_trace", null) } returns dump
    }

    private fun engine() = AudioRecordingEngine().apply { setCaptureModesForTest(daemon = true, handoff = false) }

    @Test fun `a direct call has its own token, never 0, stable through the call, different from the next call's, and 0 once released`() {
        val a = engine(); val b = engine()
        assertNotEquals(0L, a.routeCallToken)
        assertEquals(a.routeCallToken, a.routeCallToken)
        assertNotEquals(a.routeCallToken, b.routeCallToken)
        assertFalse("no handoff is open: a far-side change is the composite's own", a.isHandoffCall)
        a.release()
        assertEquals("a released call presents no token", 0L, a.routeCallToken)
    }

    @Test fun `at a direct call's release the recorder's composite records are read, kept for the route's end, and its gaps go to the details file`() {
        val bd = binder()
        RecorderConnection.onBinderReceived(recorder(bd, "c1;LEVELS;START;3000;0;1000;0\nc1;GAP;NONE;1000;500;0;0\nc1;GAP;NONE;9000;20;0;0"))
        val e = engine().also { it.rememberStartBinderForTest(bd) }
        e.release()
        val dump = CapturedCompositeTrace.take(e.captureSessionId)
        assertTrue(dump.toString(), dump != null && dump.contains("LEVELS;START"))
        val gaps = CapturedGaps.take(e.captureSessionId)
        assertEquals(listOf(1_000L to 500L, 9_000L to 20L), gaps.map { it.startMs to it.lengthMs })
    }

    @Test fun `an unreadable or empty dump changes nothing and publishes no gap`() {
        val bd = binder()
        RecorderConnection.onBinderReceived(recorder(bd, null))
        val e = engine().also { it.rememberStartBinderForTest(bd) }
        e.release()
        assertNull(CapturedCompositeTrace.take(e.captureSessionId))
        assertTrue(CapturedGaps.take(e.captureSessionId).isEmpty())
    }
}
