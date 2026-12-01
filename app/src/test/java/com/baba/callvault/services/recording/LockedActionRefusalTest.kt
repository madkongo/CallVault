/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Intent
import android.os.Looper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Duration

/**
 * W3-G13 §16.4 through the real [RecordingForegroundService] on API 30: a notification button that reaches the service while the
 * phone reads locked is held for one settle and then refused; what the unlock step sent, and a hang-up stop, are never held.
 * The refusal and the settled apply each leave one always-on line, which is what is read here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class LockedActionRefusalTest {

    private val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before
    fun setUp() {
        ShadowLog.clear()
        // The fence reads this; Robolectric's KeyguardManager shadow answers it.
        lock(true)
    }

    private fun lock(locked: Boolean) {
        shadowOf(app.getSystemService(android.app.KeyguardManager::class.java)).setIsDeviceLocked(locked)
    }

    private fun lines(): List<String> = ShadowLog.getLogs().filter { it.tag == "CV:RecordingForegroundService" }.map { it.msg }

    private fun deliver(extra: (Intent) -> Unit): RecordingForegroundService {
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        service.onStartCommand(Intent(RecordingForegroundService.ACTION_STOP_RECORDING).also(extra), 0, 1)
        return service
    }

    private fun send(extra: (Intent) -> Unit) {
        deliver(extra)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(800))
    }

    private fun refused() = lines().any { it.contains("STOP refused") }
    private fun settled() = lines().any { it.contains("STOP applied") }

    /** The Stop really ran: with no session behind it, the carrier's stop path says it is leaving standby. */
    private fun applied() = lines().any { it.contains("exiting standby state") }

    @Test
    fun `a notification stop while locked is refused after the settle and the stop is not applied`() {
        send { it.putExtra(LockScreenActions.EXTRA_FROM_NOTIFICATION, true) }
        assertTrue(lines().toString(), refused())
        assertFalse(lines().toString(), applied())
        assertFalse(settled())
    }

    @Test
    fun `a notification stop through the unlock step is applied and never refused, even if the lock still reads locked`() {
        send {
            it.putExtra(LockScreenActions.EXTRA_FROM_NOTIFICATION, true)
            it.putExtra(LockScreenActions.EXTRA_VIA_UNLOCK, true)
        }
        assertTrue(lines().toString(), applied())
        assertFalse(lines().toString(), refused())
        assertFalse(settled())
    }

    @Test
    fun `a stop with no notification extra, the hang-up stop, is applied while locked`() {
        send { }
        assertTrue(lines().toString(), applied())
        assertFalse(lines().toString(), refused())
    }

    @Test
    fun `a notification stop that reads unlocked is applied at once with no settle`() {
        lock(false)
        send { it.putExtra(LockScreenActions.EXTRA_FROM_NOTIFICATION, true) }
        assertTrue(lines().toString(), applied())
        assertFalse(refused())
        assertFalse(settled())
    }

    @Test
    fun `a notification stop that reads locked and is unlocked 60 ms later is applied after the settle`() {
        deliver { it.putExtra(LockScreenActions.EXTRA_FROM_NOTIFICATION, true) }
        assertFalse("held until the lock settles", applied())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60))
        lock(false)
        app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        assertTrue(lines().toString(), settled())
        assertTrue(lines().toString(), applied())
        assertFalse(refused())
    }
}
