/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** W3-G13 §2.1, §16.7 L4 through the real [UnlockThenActActivity] on API 30: the wiring around the decision UnlockFlowTest covers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class UnlockThenActActivityTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val km get() = shadowOf(app.getSystemService(KeyguardManager::class.java))
    private val stop = RecordingForegroundService.ACTION_STOP_RECORDING

    @Before
    fun setUp() {
        km.setIsDeviceLocked(true)
        km.setKeyguardLocked(true)
        // Nothing left from an earlier test.
        while (shadowOf(app).nextStartedService != null) { /* drain */ }
    }

    private fun open(action: String?) = Robolectric.buildActivity(
        UnlockThenActActivity::class.java,
        Intent(app, UnlockThenActActivity::class.java).apply { if (action != null) putExtra(LockScreenActions.EXTRA_ACTION, action) },
    ).create()

    @Test
    fun `a locked phone stays up until the unlock succeeds, then sends one marked stop and finishes`() {
        val controller = open(stop)
        assertFalse("alive while the unlock screen covers it", controller.get().isFinishing)
        assertNull("nothing before the unlock", shadowOf(app).nextStartedService)
        km.setKeyguardLocked(false) // delivers onDismissSucceeded
        val sent = shadowOf(app).nextStartedService
        assertEquals(RecordingForegroundService::class.java.name, sent.component?.className)
        assertEquals(stop, sent.action)
        assertTrue(sent.getBooleanExtra(LockScreenActions.EXTRA_VIA_UNLOCK, false))
        assertFalse(sent.hasExtra(LockScreenActions.EXTRA_FROM_NOTIFICATION))
        assertNull("one send only", shadowOf(app).nextStartedService)
        assertTrue(controller.get().isFinishing)
    }

    @Test
    fun `a voip action goes to the keep-alive service`() {
        open(DaemonKeepAliveService.ACTION_VOIP_PAUSE)
        km.setKeyguardLocked(false)
        val sent = shadowOf(app).nextStartedService
        assertEquals(DaemonKeepAliveService::class.java.name, sent.component?.className)
        assertEquals(DaemonKeepAliveService.ACTION_VOIP_PAUSE, sent.action)
    }

    @Test
    fun `an unlocked phone sends at once and finishes`() {
        km.setIsDeviceLocked(false)
        val controller = open(stop)
        assertEquals(stop, shadowOf(app).nextStartedService?.action)
        assertTrue(controller.get().isFinishing)
    }

    @Test
    fun `destroyed with no answer sends nothing, even if the unlock succeeds later`() {
        val controller = open(stop)
        controller.destroy()
        km.setKeyguardLocked(false)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `a request left open past the limit finishes with nothing sent, and a later success sends nothing`() {
        val controller = open(stop)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(UnlockFlow.MAX_WAIT_MS + 1_000))
        assertTrue(controller.get().isFinishing)
        km.setKeyguardLocked(false)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `a success that arrives after the limit by the event path, before the timer ran, sends nothing and finishes`() {
        val controller = open(stop)
        // The clock moves but no queued task runs, so only the late answer itself can end the request.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(UnlockFlow.MAX_WAIT_MS + 1_000))
        assertFalse("the timer has not fired yet", controller.get().isFinishing)
        km.setKeyguardLocked(false)
        assertNull("too late: nothing is sent", shadowOf(app).nextStartedService)
        assertTrue(controller.get().isFinishing)
    }

    @Test
    fun `a success just inside the limit by the event path still sends the stop`() {
        val controller = open(stop)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(UnlockFlow.MAX_WAIT_MS - 1_000))
        km.setKeyguardLocked(false)
        assertEquals(stop, shadowOf(app).nextStartedService?.action)
        assertTrue(controller.get().isFinishing)
    }

    @Test
    fun `an action outside the six finishes at once and sends nothing`() {
        val controller = open("com.baba.callvault.MANUAL_START")
        assertTrue(controller.get().isFinishing)
        km.setKeyguardLocked(false)
        assertNull(shadowOf(app).nextStartedService)
    }
}
