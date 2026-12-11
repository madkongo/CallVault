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
import com.baba.callvault.services.recording.RecordingForegroundService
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

/**
 * G12-A1 (design §2.2, §9 CarrierDecisionWiringTest), through the real [CallSessionManager.handlePhoneState]: each of the six
 * branches writes exactly one always-on decision line (with debug logging off: the #402(d) rule, an AppLogger line is not enough),
 * with no number; the master-off branch, evaluated again by a second OFFHOOK, still writes one; and a refused start that is
 * evaluated again (G06's M6) writes one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarrierDecisionWiringTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private class Ctx(base: Context) : ContextWrapper(base) {
        var refuse = 0
        override fun getApplicationContext(): Context = this
        override fun startForegroundService(service: Intent): ComponentName? {
            if (refuse > 0) {
                refuse--
                throw IllegalStateException("refused by the test")
            }
            return service.component
        }
    }

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private lateinit var ctx: Ctx
    private lateinit var manager: CallSessionManager

    private val number = "+15555550123"

    @Before
    fun setUp() {
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
        File(app.filesDir, "usb_debugging_events.txt").delete()
        prefs.setRecordingState(RecordingState.ACTIVE)
        prefs.setVoipRecordingEnabled(false)
        prefs.setLoggingEnabled(false)
        prefs.setRecordFromAnswerEnabled(false)
        shadowOf(app).grantPermissions(android.Manifest.permission.READ_CALL_LOG, android.Manifest.permission.READ_PHONE_STATE)
        RecordingForegroundService.lastCallCommandHandledAtMs = 0L
        ctx = Ctx(app)
        manager = CallSessionManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(ctx)
    }

    @After
    fun tearDown() {
        com.baba.callvault.services.recording.AppCallMissWatch.resetForTest()
        AlwaysOnWriter.resetForTest()
    }

    private fun decisionLines(): List<String> =
        CallDecisionJournal.readForReport(app).orEmpty().lines().filter { it.contains("phone call decision:") }

    /** One OFFHOOK; its evaluation hops to a worker and back to main. Waits (bounded) until [lines] decision lines are written. */
    private fun offhook(lines: Int = 1) {
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK, number, numberProven = true)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (decisionLines().size < lines && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertOneLine(expected: String) {
        val lines = decisionLines()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().contains("phone call decision: $expected"))
        assertTrue(lines.single(), Regex("""dir=out callAt=\d{13} settings=\[master=""").containsMatchIn(lines.single()))
        val everything = CallDecisionJournal.readForReport(app).orEmpty() + UsbDebuggingEvents.readForReport(app).orEmpty()
        assertFalse("no number in any always-on line", everything.contains("5555550123"))
    }

    @Test
    fun `master off - one line, even after a second OFFHOOK`() {
        prefs.setRecordingState(RecordingState.STOPPED)
        offhook()
        offhook()
        assertOneLine("NOT STARTED (master_off: recording is switched off in the app)")
        assertTrue(decisionLines().single().contains("settings=[master=off "))
    }

    @Test
    fun `phone-call recording off - calls_off`() {
        prefs.setCarrierRecordingEnabled(false)
        offhook()
        assertOneLine("NOT STARTED (calls_off: phone-call recording is off)")
    }

    @Test
    fun `auto-record on - RECORD`() {
        prefs.setAutoRecordOutgoingEnabled(true)
        offhook()
        assertOneLine("RECORD (auto-record on for this direction)")
    }

    @Test
    fun `record from answer - RECORD_AT_ANSWER`() {
        prefs.setAutoRecordOutgoingEnabled(true)
        prefs.setRecordFromAnswerEnabled(true)
        offhook()
        assertOneLine("RECORD_AT_ANSWER (starts when the call is answered)")
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_IDLE, null)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `auto-record off - OFFER`() {
        prefs.setAutoRecordOutgoingEnabled(false)
        offhook()
        assertOneLine("OFFER (auto-record off for this direction; recorded only if Record is tapped)")
    }

    @Test
    fun `a rule skip - OFFER_QUIET with the rule`() {
        prefs.setAutoRecordOutgoingEnabled(true)
        prefs.setIgnoreContactsModeOutgoing(AppPreferences.IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsOutgoing(emptySet())
        offhook()
        assertOneLine("OFFER_QUIET (rule record-only-selected; recorded only if Record is tapped)")
        assertTrue(decisionLines().single().contains("contactsOut=ONLY_SELECTED/0]"))
    }

    @Test
    fun `a refused start evaluated again (M6) writes one line`() {
        prefs.setAutoRecordOutgoingEnabled(true)
        ctx.refuse = 1
        offhook()
        offhook()
        assertOneLine("RECORD (auto-record on for this direction)")
    }

    @Test
    fun `a flood of 600 lines just before the decision - the decision survives and each file marks its own drops`() {
        prefs.setAutoRecordOutgoingEnabled(true)
        com.baba.callvault.server.DebugFaults.readForTest = { "always_on_flood=600" }
        AlwaysOnWriter.holdForTest = true   // the writer drains nothing meanwhile: the shared lane fills, as in a real burst
        try {
            manager.handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK, number, numberProven = true)
            // Until the evaluation has run: the decision is queued in the decisions file's own lane (nothing drains it meanwhile).
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!AlwaysOnWriter.headerLine().contains("call_decisions.txt:queued=1,") && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue(AlwaysOnWriter.headerLine(), AlwaysOnWriter.headerLine().contains("usb_debugging_events.txt:queued=512,droppedNotYetMarked="))
        } finally {
            com.baba.callvault.server.DebugFaults.readForTest = null
            AlwaysOnWriter.holdForTest = false
        }
        val journal = CallDecisionJournal.readForReport(app).orEmpty()
        val shared = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertEquals(journal, 1, journal.lines().count { it.contains("phone call decision: RECORD (auto-record on for this direction)") })
        assertFalse("no drops in the decisions file, so no marker there", journal.contains("lines dropped"))
        assertEquals(shared, 1, Regex("""\(always-on writer: \d+ lines dropped, queue full\)""").findAll(shared).count())
        assertTrue(shared, shared.contains("debug fault: always-on flood line"))
    }

    @Test
    fun `master off, then recorded at a later OFFHOOK of the same call - a second line with the new decision`() {
        prefs.setRecordingState(RecordingState.STOPPED)
        prefs.setAutoRecordOutgoingEnabled(true)
        offhook()
        prefs.setRecordingState(RecordingState.ACTIVE)
        offhook(lines = 2)
        val lines = decisionLines()
        assertEquals(lines.toString(), 2, lines.size)
        assertTrue(lines[0].contains("NOT STARTED (master_off: "))
        assertTrue(lines[1].contains("RECORD (auto-record on for this direction)"))
    }

    @Test
    fun `the next call gets its own line`() {
        prefs.setAutoRecordOutgoingEnabled(false)
        offhook()
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_IDLE, null)
        shadowOf(Looper.getMainLooper()).idle()
        offhook(lines = 2)
        assertEquals(2, decisionLines().size)
    }
}
