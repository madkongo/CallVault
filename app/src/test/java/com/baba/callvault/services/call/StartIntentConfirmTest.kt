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
import android.os.SystemClock
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.services.recording.RecordingForegroundService
import com.baba.callvault.testing.IsolatedWorkManagerRule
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
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Sweep M6: a call's start command was marked as sent even when Android refused it, or when the service never handled it, so the
 * call got no second attempt. Driven through the real [CallSessionManager] and [RecordingServiceCommander].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StartIntentConfirmTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    /** The app context, with `startForegroundService` counted and refusable. */
    private class Ctx(base: Context) : ContextWrapper(base) {
        var refuse = 0
        val starts = mutableListOf<String?>()
        override fun getApplicationContext(): Context = this
        override fun startForegroundService(service: Intent): ComponentName? {
            starts += service.action
            if (refuse > 0) {
                refuse--
                throw IllegalStateException("refused by the test")
            }
            return service.component
        }
    }

    private val app: Context = ApplicationProvider.getApplicationContext()
    private lateinit var ctx: Ctx
    private lateinit var manager: CallSessionManager

    @Before
    fun setUp() {
        // The manager queues call-end work: into our own WorkManager
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(app).setVoipRecordingEnabled(false)
        RecordingForegroundService.lastCallCommandHandledAtMs = 0L
        ctx = Ctx(app)
        manager = CallSessionManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(ctx)
    }

    @org.junit.After
    fun tearDown() {
        com.baba.callvault.services.recording.AppCallMissWatch.resetForTest()   // the manager registered its evidence reader (#469)
    }

    /** One OFFHOOK broadcast, then waits (bounded) for its evaluation, which hops to a worker and back to main. */
    private fun offhook(expectedStarts: Int) {
        manager.handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK, "+15555550123", numberProven = true)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (ctx.starts.count { it != RecordingForegroundService.ACTION_STOP_RECORDING } < expectedStarts && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun startCount() = ctx.starts.count { it != RecordingForegroundService.ACTION_STOP_RECORDING }

    @Test
    fun `a refused start is sent once more at the next phone-state change`() {
        ctx.refuse = 1
        offhook(expectedStarts = 1)
        assertEquals(1, startCount())
        offhook(expectedStarts = 2)
        assertEquals("one re-send after the refusal", 2, startCount())
    }

    @Test
    fun `a start refused twice is not sent a third time`() {
        ctx.refuse = 2
        offhook(1)
        offhook(2)
        offhook(3)
        assertEquals(2, startCount())
    }

    @Test
    fun `a start the service never handled is sent once more after the grace`() {
        offhook(1)
        ShadowSystemClock.advanceBy(Duration.ofMillis(StartIntentConfirm.CONFIRM_GRACE_MS + 1))
        offhook(2)
        assertEquals(2, startCount())
        ShadowSystemClock.advanceBy(Duration.ofMillis(StartIntentConfirm.CONFIRM_GRACE_MS + 1))
        offhook(3)
        assertEquals("one re-send per call at most", 2, startCount())
    }

    @Test
    fun `a start the service handled is never sent again`() {
        offhook(1)
        RecordingForegroundService.lastCallCommandHandledAtMs = SystemClock.elapsedRealtime()
        ShadowSystemClock.advanceBy(Duration.ofMillis(StartIntentConfirm.CONFIRM_GRACE_MS + 1))
        offhook(2)
        assertEquals(1, startCount())
    }

    @Test
    fun `the commander answers false only for a refused start`() {
        val c = Ctx(app)
        c.refuse = 1
        assertFalse(RecordingServiceCommander(c).send(RecordingForegroundService.ACTION_START_RECORDING))
        assertTrue(RecordingServiceCommander(c).send(RecordingForegroundService.ACTION_START_RECORDING))
    }

    @Test
    fun `policy - refusals and confirmations`() {
        assertEquals(StartIntentConfirm.AfterSend.LOCK, StartIntentConfirm.afterSend(sent = true, refusalsBefore = 1))
        assertEquals(StartIntentConfirm.AfterSend.RETRY_ONCE, StartIntentConfirm.afterSend(sent = false, refusalsBefore = 0))
        assertEquals(StartIntentConfirm.AfterSend.GIVE_UP, StartIntentConfirm.afterSend(sent = false, refusalsBefore = 1))
        assertFalse("within the grace", StartIntentConfirm.resendUnconfirmed(1_000, 0, false, 1_000 + StartIntentConfirm.CONFIRM_GRACE_MS - 1))
        assertTrue(StartIntentConfirm.resendUnconfirmed(1_000, 0, false, 1_000 + StartIntentConfirm.CONFIRM_GRACE_MS))
        assertFalse("handled after the send", StartIntentConfirm.resendUnconfirmed(1_000, 1_200, false, 9_000))
        assertFalse("already re-sent", StartIntentConfirm.resendUnconfirmed(1_000, 0, true, 9_000))
    }
}
