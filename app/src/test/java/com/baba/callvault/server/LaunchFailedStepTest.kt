/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** BabApps #701 point 2: a launch that brought no recorder says at which step it failed, and one that never got the lock says so. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LaunchFailedStepTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        RecorderConnection.forceClear(TestDropReason.R)
    }

    @After
    fun tearDown() {
        unmockkAll()
        RecorderConnection.forceClear(TestDropReason.R)
    }

    private fun lines(text: String) = UsbDebuggingEvents.readForReport(app).orEmpty().lines().filter { text in it }

    @Test
    fun `a launch with no ADB connection finishes with that step`() {
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        every { AdbShell.ensureConnected(any()) } returns false
        every { AdbShell.forceReconnect(any()) } returns false
        assertFalse(RecorderServerLauncher.ensureServerRunning(app, LaunchContext(BringUpCaller.OTHER), 3_000L))
        val said = lines("daemon launch for OTHER finished:")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), said.single().endsWith("lastfailed=NOT_CONNECTED"))
    }

    @Test
    fun `a launch stopped while another run holds the lock says it did not start`() {
        val held = CountDownLatch(1); val release = CountDownLatch(1)
        val holder = thread(name = "test-lock-holder") {
            AdbShell.heavyAdbLock.withLockBlocking("a test") { held.countDown(); release.await(20, TimeUnit.SECONDS) }
        }
        try {
            assertTrue(held.await(10, TimeUnit.SECONDS))
            val launch = LaunchContext(BringUpCaller.OFFLINE_RECORDING)
            assertFalse(RelaunchLockStop.withStop({ true }) { RecorderServerLauncher.ensureServerRunning(app, launch, 1_000L) })
        } finally {
            release.countDown(); holder.join(10_000)
        }
        val said = lines("daemon launch for OFFLINE_RECORDING")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), said.single().endsWith("not started: lastfailed=LOCK_NOT_TAKEN"))
    }
}
