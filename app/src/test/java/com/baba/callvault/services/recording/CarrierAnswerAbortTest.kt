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
import org.junit.Assert.assertFalse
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
        val via = CarrierAnswerAbort.signal(context, detectorAbort = { aborted++; true }, endCoordinator = { coordinator++ })
        assertEquals(CarrierAnswerAbort.Via.DETECTOR, via)
        assertEquals("done before signal() returns, so before the phone-call start is handled", 1, aborted)
        assertEquals(0, coordinator)
    }

    @Test
    fun `no detector - the coordinator ends the app call directly, never a service start`() {
        var coordinator = 0
        val via = CarrierAnswerAbort.signal(context, detectorAbort = null, isRecording = { true }, endCoordinator = { coordinator++ })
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
        VoipArmState.abortForCarrierCall = { hooked++; true }
        try {
            assertEquals(CarrierAnswerAbort.Via.DETECTOR, CarrierAnswerAbort.signal(context, endCoordinator = {}))
            assertEquals(1, hooked)
        } finally {
            VoipArmState.resetForTest()
        }
    }

    private fun log(): String = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty()

    @Test
    fun `L3 - a detector that held no app call while the recorder still records - ended through the coordinator, said so`() {
        var coordinator = 0
        val via = CarrierAnswerAbort.signal(context, detectorAbort = { false }, isRecording = { true }, endCoordinator = { coordinator++ })
        assertEquals(CarrierAnswerAbort.Via.COORDINATOR, via)
        assertEquals("the recording the detector does not hold is still stopped", 1, coordinator)
        assertTrue(log().contains("the detector held no app call; the app-call recording's stop was begun through its coordinator"))
        assertFalse("never 'ended by its detector' when it ended nothing", log().contains("ended in process by its detector"))
    }

    @Test
    fun `L3 - a detector that held none and nothing records - nothing to end, said so`() {
        var coordinator = 0
        val via = CarrierAnswerAbort.signal(context, detectorAbort = { false }, isRecording = { false }, endCoordinator = { coordinator++ })
        assertEquals(CarrierAnswerAbort.Via.NOTHING_RECORDING, via)
        assertEquals(0, coordinator)
        assertTrue(log().contains("the detector held no app call, and nothing records an app call any more; nothing to end"))
    }

    @Test
    fun `L3 - an abort posted off the main thread is said to be unconfirmed`() {
        var coordinator = 0
        val via = CarrierAnswerAbort.signal(context, detectorAbort = { null }, isRecording = { true }, endCoordinator = { coordinator++ })
        assertEquals(CarrierAnswerAbort.Via.POSTED, via)
        assertEquals("the posted detector stop is not doubled by a second stop", 0, coordinator)
        assertTrue(log().contains("not confirmed before the phone call's start"))
    }
}
