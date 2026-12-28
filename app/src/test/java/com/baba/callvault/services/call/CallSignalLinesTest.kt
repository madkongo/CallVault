/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import com.baba.callvault.testing.IsolatedWorkManagerRule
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
import java.io.File

/** BabApps #701 points 11 and 12: a second call that is never judged, and a call that ended before it was, each leave one line; through the real [CallSessionManager.handlePhoneState]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallSignalLinesTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private class Ctx(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun startForegroundService(service: Intent): ComponentName? = service.component
    }

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private lateinit var manager: CallSessionManager
    private val first = "+15555550123"
    private val second = "+15555550199"

    @Before
    fun setUp() {
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
        File(app.filesDir, "usb_debugging_events.txt").delete()
        prefs.setRecordingState(RecordingState.ACTIVE)
        prefs.setVoipRecordingEnabled(false)
        prefs.setAutoRecordOutgoingEnabled(true)
        prefs.setRecordFromAnswerEnabled(false)
        manager = CallSessionManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(Ctx(app))
    }

    @After
    fun tearDown() {
        com.baba.callvault.services.recording.AppCallMissWatch.resetForTest()
        AlwaysOnWriter.resetForTest()
    }

    private fun decisions(text: String) = CallDecisionJournal.readForReport(app).orEmpty().lines().filter { text in it }
    private fun shared(text: String) = UsbDebuggingEvents.readForReport(app).orEmpty().lines().filter { text in it }
    private fun state(state: String, number: String? = null) = manager.handlePhoneState(state, number, numberProven = number != null)

    private fun untilDecided() {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (decisions("phone call decision:").isEmpty() && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a second call ringing during a decided one leaves one line per ring, and no number`() {
        state(TelephonyManager.EXTRA_STATE_OFFHOOK, first)
        untilDecided()
        state(TelephonyManager.EXTRA_STATE_RINGING)
        state(TelephonyManager.EXTRA_STATE_RINGING, second) // the same ring, now with its number
        assertEquals(1, decisions("a second call rang during this one:").size)
        assertTrue(decisions("a second call rang").single().endsWith("(this call decided=true)"))
        state(TelephonyManager.EXTRA_STATE_OFFHOOK)
        state(TelephonyManager.EXTRA_STATE_RINGING)
        assertEquals("another ring is another call", 2, decisions("a second call rang during this one:").size)
        state(TelephonyManager.EXTRA_STATE_IDLE)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("a decided call that ends says nothing more", emptyList<String>(), shared("ended before anything was decided"))
        assertFalse((CallDecisionJournal.readForReport(app).orEmpty() + UsbDebuggingEvents.readForReport(app).orEmpty()).contains("5555550199"))
    }

    @Test
    fun `a call that ends before its decision says so, with whether it was ever picked up`() {
        state(TelephonyManager.EXTRA_STATE_OFFHOOK, first)
        state(TelephonyManager.EXTRA_STATE_IDLE)
        state(TelephonyManager.EXTRA_STATE_IDLE)
        val said = decisions("phone call ended before anything was decided:")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), "offhook=true after=" in said.single())
    }

    @Test
    fun `an ordinary missed call goes to the shared file only`() {
        val notes = CallSignalNotes(app) { 5_000L }
        notes.onState(TelephonyManager.CALL_STATE_RINGING, decided = false)
        notes.onState(TelephonyManager.CALL_STATE_IDLE, decided = false)
        assertEquals(1, shared("phone call ended before anything was decided: offhook=false after=0 ms").size)
        assertEquals(emptyList<String>(), decisions("ended before anything was decided"))
    }

    @Test
    fun `701 the end of a phone call asks for the recorder read that the call turned away`() {
        io.mockk.mockkObject(com.baba.callvault.services.recording.RecorderLeftovers)
        try {
            state(TelephonyManager.EXTRA_STATE_OFFHOOK, first)
            io.mockk.verify(exactly = 0) { com.baba.callvault.services.recording.RecorderLeftovers.onAnyCallEnded(any()) }
            state(TelephonyManager.EXTRA_STATE_IDLE)
            io.mockk.verify(exactly = 1) { com.baba.callvault.services.recording.RecorderLeftovers.onAnyCallEnded(any()) }
        } finally {
            io.mockk.unmockkObject(com.baba.callvault.services.recording.RecorderLeftovers)
        }
    }
}
