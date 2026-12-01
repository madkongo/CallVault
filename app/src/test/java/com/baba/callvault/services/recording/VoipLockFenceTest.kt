/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Duration

/**
 * W3-G13 §2.1, §16.4 through the real [DaemonKeepAliveService] on API 30: the app-call notice's Stop, Pause and Resume that reach
 * the service from the notification while the phone reads locked are held for one settle, then applied (the phone finished
 * unlocking) or refused with the held notice put back. What the unlock step sent is never held. "Applied" is read from what the
 * command does: Stop ends the VoIP call ([VoipRecordingCoordinator.callEndCount]), Pause and Resume reach setPaused (its own line).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class VoipLockFenceTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val looper get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        ShadowLog.clear()
        lock(true)
    }

    @After
    fun tearDown() {
        SharedStatusNotice.release(SharedStatusNotice.Owner.VOIP)
    }

    private fun lock(locked: Boolean) {
        shadowOf(app.getSystemService(android.app.KeyguardManager::class.java)).setIsDeviceLocked(locked)
    }

    private fun lines(): List<String> = ShadowLog.getLogs().filter { it.tag == "CV:DaemonKeepAlive" }.map { it.msg }

    private fun serviceFor(): DaemonKeepAliveService =
        Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java)).create().get()

    private fun tap(service: DaemonKeepAliveService, action: String, vararg extras: String): Int {
        val before = VoipRecordingCoordinator.callEndCount
        service.onStartCommand(Intent(action).also { i -> extras.forEach { i.putExtra(it, true) } }, 0, 1)
        return before
    }

    private fun fromNotification() = arrayOf(LockScreenActions.EXTRA_FROM_NOTIFICATION)

    private fun stopApplied(before: Int) = VoipRecordingCoordinator.callEndCount == before + 1
    private fun pauseReached() = ShadowLog.getLogs().any { l -> l.msg.contains("Pause pressed with no VoIP recording running") }
    private fun refused(word: String) = lines().any { it.contains("$word refused") }
    private fun settledLine(word: String) = lines().any { it.contains("$word applied") }

    @Test
    fun `a notification stop while locked is held, then refused with the held notice put back`() {
        val held = VoipRecordingNotification.build(app, "WhatsApp", 0, false, false)
        SharedStatusNotice.claim(SharedStatusNotice.Owner.VOIP, held)
        val service = serviceFor()
        val before = tap(service, DaemonKeepAliveService.ACTION_VOIP_STOP, *fromNotification())
        assertTrue("nothing runs before the settle", VoipRecordingCoordinator.callEndCount == before)
        looper.idleFor(Duration.ofMillis(800))
        assertTrue(lines().toString(), refused("STOP"))
        assertFalse("the stop must not run", stopApplied(before))
        assertFalse(settledLine("STOP"))
        assertSame("the held notice is put back as the foreground notice", held, shadowOf(service).lastForegroundNotification)
    }

    @Test
    fun `a notification stop that reads locked and is unlocked 60 ms later is applied after the settle`() {
        val service = serviceFor()
        val before = tap(service, DaemonKeepAliveService.ACTION_VOIP_STOP, *fromNotification())
        assertFalse(stopApplied(before))
        looper.idleFor(Duration.ofMillis(60))
        lock(false)
        app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        looper.idleFor(Duration.ofMillis(10))
        assertTrue(lines().toString(), settledLine("STOP"))
        assertTrue(stopApplied(before))
        assertFalse(refused("STOP"))
    }

    @Test
    fun `a notification stop that reads unlocked is applied at once`() {
        lock(false)
        val service = serviceFor()
        val before = tap(service, DaemonKeepAliveService.ACTION_VOIP_STOP, *fromNotification())
        assertTrue(stopApplied(before))
        assertFalse(refused("STOP"))
        assertFalse(settledLine("STOP"))
    }

    @Test
    fun `stop, pause and resume sent by the unlock step are applied while the lock still reads locked`() {
        val service = serviceFor()
        val both = arrayOf(LockScreenActions.EXTRA_FROM_NOTIFICATION, LockScreenActions.EXTRA_VIA_UNLOCK)
        val before = tap(service, DaemonKeepAliveService.ACTION_VOIP_STOP, *both)
        assertTrue(stopApplied(before))
        tap(service, DaemonKeepAliveService.ACTION_VOIP_PAUSE, *both)
        assertTrue(pauseReached())
        ShadowLog.clear()
        tap(service, DaemonKeepAliveService.ACTION_VOIP_RESUME, *both)
        assertTrue(pauseReached())
        looper.idleFor(Duration.ofMillis(800))
        assertFalse(refused("STOP") || refused("PAUSE") || refused("RESUME"))
    }

    @Test
    fun `pause and resume from the notification while locked are refused and never reach the recorder`() {
        val service = serviceFor()
        tap(service, DaemonKeepAliveService.ACTION_VOIP_PAUSE, *fromNotification())
        tap(service, DaemonKeepAliveService.ACTION_VOIP_RESUME, *fromNotification())
        looper.idleFor(Duration.ofMillis(800))
        assertTrue(lines().toString(), refused("PAUSE"))
        assertTrue(lines().toString(), refused("RESUME"))
        assertFalse(pauseReached())
    }

    @Test
    fun `a stop with no notification extra, the call's own end, is applied while locked`() {
        val service = serviceFor()
        val before = tap(service, DaemonKeepAliveService.ACTION_VOIP_STOP)
        assertTrue(stopApplied(before))
        assertEquals(false, refused("STOP"))
    }
}
