/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.Context
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.services.recording.VoipArmState
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.services.recording.VoipTelephonyGate
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Sweep H3 through the REAL CallSessionManager: an answered phone call during an app-call recording ends it in process, at once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarrierAnswerAbortWiringTest {

    private val app: Context = ApplicationProvider.getApplicationContext()

    private fun setRecording(on: Boolean) {
        VoipRecordingCoordinator::class.java.getDeclaredField("recording").apply { isAccessible = true }.setBoolean(VoipRecordingCoordinator, on)
    }

    @Before
    fun setUp() {
        VoipArmState.resetForTest()
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        mockkObject(VoipTelephonyGate)
        every { VoipTelephonyGate.managedCallInProgress(any()) } returns true
    }

    @After
    fun tearDown() {
        setRecording(false)
        unmockkAll()
        VoipArmState.resetForTest()
    }

    private fun manager(): CallSessionManager = CallSessionManager::class.java.getDeclaredConstructor(Context::class.java)
        .apply { isAccessible = true }.newInstance(app)

    @Test
    fun `an off-hook carrier call during an app-call recording runs the detector's abort before handlePhoneState returns`() {
        var aborted = 0
        VoipArmState.abortForCarrierCall = { aborted++; true }
        setRecording(true)
        manager().handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK, "+15555550123")
        assertEquals(1, aborted)
    }

    @Test
    fun `no app-call recording - nothing is aborted`() {
        var aborted = 0
        VoipArmState.abortForCarrierCall = { aborted++; true }
        manager().handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK, "+15555550123")
        assertEquals(0, aborted)
    }
}
