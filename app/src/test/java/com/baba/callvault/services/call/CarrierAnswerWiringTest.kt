/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.recording.CarrierAnswerAbort
import com.baba.callvault.services.recording.RecordingForegroundService
import com.baba.callvault.services.recording.VoipArmState
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.testing.IsolatedWorkManagerRule
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Sweep H3 and review L3 through the real [CallSessionManager.handlePhoneState]: an answered phone call during an app-call
 * recording ends the app call in process BEFORE the phone-call service gets its first command for the call (its standby or start), and a detector that held no app call
 * never counts as "ended": the recording is stopped through the coordinator, and the line says what happened.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarrierAnswerWiringTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    /** The app context: Telecom says a carrier call is up; every service start is recorded in [events] in order. */
    private class Ctx(base: Context, private val events: MutableList<String>) : ContextWrapper(base) {
        private val telecom = mockk<TelecomManager>(relaxed = true).also { every { it.isInManagedCall } returns true }
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = if (name == Context.TELECOM_SERVICE) telecom else super.getSystemService(name)
        override fun startForegroundService(service: Intent): ComponentName? {
            events += "start:${service.action}"
            return service.component
        }
    }

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val events = mutableListOf<String>()
    private lateinit var manager: CallSessionManager

    private val recordingField = VoipRecordingCoordinator::class.java.getDeclaredField("recording").apply { isAccessible = true }

    @Before
    fun setUp() {
        // The manager queues call-end work: into our own WorkManager
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(app).setVoipRecordingEnabled(false)
        RecordingForegroundService.lastCallCommandHandledAtMs = 0L
        VoipArmState.resetForTest()
        recordingField.set(null, true)   // an app call is being recorded when the phone call is answered
        CarrierAnswerAbort.coordinatorEnd = { events += "coordinator end" }
        manager = CallSessionManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(Ctx(app, events))
    }

    @After
    fun tearDown() {
        recordingField.set(null, false)
        VoipArmState.resetForTest()
        com.baba.callvault.services.recording.AppCallMissWatch.resetForTest()   // the manager registered its evidence reader
        CarrierAnswerAbort.coordinatorEnd = { VoipRecordingCoordinator.endInBackground(it, android.os.SystemClock.elapsedRealtime()) }
    }

    private fun log(): String = UsbDebuggingEvents.readForReport(app).orEmpty()

    /** The phone-call service's first command for this call (its standby or its start), as recorded in [events]. */
    private fun firstServiceCommand(): Int = events.indexOfFirst { it.startsWith("start:") && !it.endsWith(RecordingForegroundService.ACTION_STOP_RECORDING) }

    /** The answered phone call's OFFHOOK, then waits (bounded) for the phone-call service's first command, which may hop to a worker. */
    private fun answer() {
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK, "+15555550123", numberProven = true)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (firstServiceCommand() < 0 && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `H3 - the detector ends the app call before the phone call's start is sent`() {
        VoipArmState.abortForCarrierCall = { events += "detector abort"; true }
        answer()
        val abort = events.indexOf("detector abort")
        val start = firstServiceCommand()
        assertTrue("the abort ran: $events", abort >= 0)
        assertTrue("the phone call's start was sent: $events", start >= 0)
        assertTrue("the app-call stop is done before the carrier start: $events", abort < start)
        assertTrue(log().contains("H3: phone call answered during an app-call recording; the app call was ended in process by its detector"))
    }

    @Test
    fun `L3 - a detector that held no app call - the recording is stopped through the coordinator before the start`() {
        VoipArmState.abortForCarrierCall = { events += "detector abort"; false }
        answer()
        val end = events.indexOf("coordinator end")
        val start = firstServiceCommand()
        assertTrue("the coordinator stopped the recording the detector did not hold: $events", end >= 0)
        assertTrue("before the carrier start: $events", start >= 0 && end < start)
        assertTrue(log().contains("the detector held no app call; the app-call recording's stop was begun through its coordinator"))
        assertFalse(log().contains("ended in process by its detector"))
    }

    @Test
    fun `no detector registered - the coordinator stops it, never a service start`() {
        answer()
        assertEquals(1, events.count { it == "coordinator end" })
        assertTrue(events.none { it.contains("CARRIER_CALL_STARTED") })
        assertTrue(log().contains("no detector registered; the app-call recording's stop was begun through its coordinator"))
    }
}
