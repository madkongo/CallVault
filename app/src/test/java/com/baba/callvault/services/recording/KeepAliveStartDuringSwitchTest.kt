/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.server.ModeSwitchRunner
import com.baba.callvault.server.SwitchPhase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * W3-G05 §14.5 / §15.2 / §16.2 (M2): while a switch holds its lease, no keep-alive start except the switch's own, through the one
 * funnel every starter uses ([DaemonKeepAliveService.startOnce]: start, boot, app start, the backup alarm, the retry).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveStartDuringSwitchTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var now = 5_000_000L

    @Before
    fun setUp() {
        ModeSwitchRunner.resetForTest()
        ModeSwitchRunner.clock = { now }
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        shadowOf(app).clearStartedServices()
    }

    @After
    fun tearDown() = ModeSwitchRunner.resetForTest()

    private fun started() = shadowOf(app).nextStartedService

    @Test
    fun `an alarm or retry start during a switch starts nothing, the switch's own start goes through`() {
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 3, SwitchPhase.TEARDOWN, PrivilegedMode.STANDALONE, ModeSwitchRunner.TEARDOWN_BOUND_MS)

            assertFalse(DaemonKeepAliveService.startOnce(app, retryAttempt = 2))
            assertFalse(DaemonKeepAliveService.startOnce(app, retryAttempt = 0))
            assertNull(started())

            assertTrue(DaemonKeepAliveService.startOnce(app, retryAttempt = 0, fromSwitch = true))
            assertEquals(DaemonKeepAliveService::class.java.name, started()?.component?.className)
        }
    }

    @Test
    fun `a step that hangs past its own bound lets starts through again`() {
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 3, SwitchPhase.VOIP, PrivilegedMode.SHIZUKU, ModeSwitchRunner.VOIP_BOUND_MS)
            now += ModeSwitchRunner.VOIP_BOUND_MS + 1
            assertTrue(DaemonKeepAliveService.startOnce(app, retryAttempt = 0))
        }
    }

    @Test
    fun `a switch waiting out the Shizuku lock in its target and in its restore keeps starts refused until it ends`() {
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 3, SwitchPhase.BRING_UP, PrivilegedMode.SHIZUKU, ModeSwitchRunner.SHIZUKU_BRING_UP_BOUND_MS)
            now += 40_000 + 15_000
            assertFalse(DaemonKeepAliveService.startOnce(app, retryAttempt = 0))
            ModeSwitchRunner.enterPhase(app, 3, SwitchPhase.RESTORE_TEARDOWN, PrivilegedMode.STANDALONE, ModeSwitchRunner.TEARDOWN_BOUND_MS)
            now += 40_000 + 6_000
            assertFalse(DaemonKeepAliveService.startOnce(app, retryAttempt = 0))
        }
        assertTrue("the lease is gone when the transaction ends", DaemonKeepAliveService.startOnce(app, retryAttempt = 0))
    }

    // ---- round 2: a skipped start is not a platform refusal ----

    @Test
    fun `a backup-alarm delivery during a switch keeps its back-off step and starts nothing`() {
        // Set up, so the delivery really reaches its start (a phone that is not set up returns before it).
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        KeepAliveBackupAlarm.arm(app, KeepAliveBackupAlarm.ArmWhy.APP_START)
        val before = KeepAliveBackupAlarm.read(app).getOrNull()?.step
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 3, SwitchPhase.TEARDOWN, PrivilegedMode.STANDALONE, ModeSwitchRunner.TEARDOWN_BOUND_MS)
            KeepAliveBackupAlarm.onDelivered(app, emptyList())
        }
        assertEquals(before, KeepAliveBackupAlarm.read(app).getOrNull()?.step)
        assertNull(started())
    }

    @Test
    fun `a start skipped by a switch queues no 3-minute retry`() {
        io.mockk.mockkObject(KeepAliveRetry)
        try {
            ModeSwitchRunner.underSwitchLock {
                ModeSwitchRunner.enterPhase(app, 3, SwitchPhase.TEARDOWN, PrivilegedMode.STANDALONE, ModeSwitchRunner.TEARDOWN_BOUND_MS)
                DaemonKeepAliveService.start(app)
                DaemonKeepAliveService.startAfterBoot(app)
            }
            io.mockk.verify(exactly = 0) { KeepAliveRetry.schedule(any(), any(), any(), any()) }
        } finally {
            io.mockk.unmockkObject(KeepAliveRetry)
        }
    }
}
