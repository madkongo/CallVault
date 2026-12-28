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
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/**
 * G12-A1 (design §2.2, §9 UnansweredOutcomeTest), through the real [CallSessionManager]: an outgoing call held for "start when
 * they answer" that ends first writes `phone call outcome: NOT STARTED (unanswered …)`; and the answer wait's own start, whose
 * reason is an unknown here (no recorder host to ask), is always on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnansweredOutcomeTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private class Ctx(base: Context) : ContextWrapper(base) {
        val actions = mutableListOf<String?>()
        override fun getApplicationContext(): Context = this
        override fun startForegroundService(service: Intent): ComponentName? {
            actions += service.action
            return service.component
        }
    }

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var ctx: Ctx
    private lateinit var manager: CallSessionManager

    @Before
    fun setUp() {
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        AlwaysOnWriter.resetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        File(app.filesDir, "call_decisions.txt").delete()
        File(app.filesDir, "usb_debugging_events.txt").delete()
        val prefs = AppPreferences(app)
        prefs.setRecordingState(RecordingState.ACTIVE)
        prefs.setVoipRecordingEnabled(false)
        prefs.setAutoRecordOutgoingEnabled(true)
        prefs.setRecordFromAnswerEnabled(true)
        ctx = Ctx(app)
        manager = CallSessionManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(ctx)
    }

    @After
    fun tearDown() {
        com.baba.callvault.services.recording.AppCallMissWatch.resetForTest()
        AlwaysOnWriter.resetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    private fun journal() = CallDecisionJournal.readForReport(app).orEmpty()

    private fun until(what: String, step: Duration = Duration.ZERO, cond: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!cond() && System.nanoTime() < deadline) {
            if (step.isZero) shadowOf(Looper.getMainLooper()).idle() else shadowOf(Looper.getMainLooper()).idleFor(step)
            Thread.sleep(10)
        }
        assertTrue(what, cond())
    }

    @Test
    fun `a call that ends while waiting for the answer says so, once`() {
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK, "+15555550123", numberProven = true)
        until("the standby was sent") { ctx.actions.contains(com.baba.callvault.services.recording.RecordingForegroundService.ACTION_STANDBY) }
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_IDLE, null)
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_IDLE, null)
        shadowOf(Looper.getMainLooper()).idle()
        val lines = journal().lines().filter { it.contains("phone call outcome:") }
        assertEquals(lines.toString(), 1, lines.size)
        // BabApps #701: with what the wait had read, so a phone that never reports the answer differs from a call nobody answered.
        assertTrue(lines.single(), Regex("""phone call outcome: NOT STARTED \(unanswered: ended while waiting for the answer; state=(null|-?\d+) polls=\d+ waited=\d+ ms\)$""").containsMatchIn(lines.single()))
    }

    @Test
    fun `the answer wait's start with no recorder host is always on, with its reason`() {
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK, "+15555550123", numberProven = true)
        until("the start went out after the host grace", Duration.ofMillis(500)) {
            journal().contains("record from answer: started after ")
        }
        val line = journal().lines().single { it.contains("record from answer:") }
        assertTrue(line, Regex("""record from answer: started after \d+ polls: no recorder host to ask \(state=null, elapsed=\d+ ms\)$""").containsMatchIn(line))
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_IDLE, null)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("a started call is not 'unanswered'", !journal().contains("unanswered"))
    }
}
