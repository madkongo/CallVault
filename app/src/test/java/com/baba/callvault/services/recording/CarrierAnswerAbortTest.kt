/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Sweep H3: the app call is ended in process for an answered phone call, and every outcome is an always-on line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarrierAnswerAbortTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `a registered detector is ended in process, synchronously`() {
        var aborted = 0
        var coordinator = 0
        val via = CarrierAnswerAbort.signal(context, detectorAbort = { aborted++ }, endCoordinator = { coordinator++ })
        assertEquals(CarrierAnswerAbort.Via.DETECTOR, via)
        assertEquals("done before signal() returns, so before the phone-call start is handled", 1, aborted)
        assertEquals(0, coordinator)
    }

    @Test
    fun `no detector - the coordinator ends the app call directly, never a service start`() {
        var coordinator = 0
        val via = CarrierAnswerAbort.signal(context, detectorAbort = null, endCoordinator = { coordinator++ })
        assertEquals(CarrierAnswerAbort.Via.COORDINATOR, via)
        assertEquals(1, coordinator)
    }

    @Test
    fun `a failure is said in the always-on log, not only the debug log`() {
        val via = CarrierAnswerAbort.signal(context, detectorAbort = { error("x") }, endCoordinator = {})
        assertEquals(CarrierAnswerAbort.Via.FAILED, via)
        assertTrue(com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().contains("ending the app call FAILED"))
    }

    @Test
    fun `the default reads the detector the keep-alive registered`() {
        VoipArmState.resetForTest()
        var hooked = 0
        VoipArmState.abortForCarrierCall = { hooked++ }
        try {
            assertEquals(CarrierAnswerAbort.Via.DETECTOR, CarrierAnswerAbort.signal(context, endCoordinator = {}))
            assertEquals(1, hooked)
        } finally {
            VoipArmState.resetForTest()
        }
    }
}
