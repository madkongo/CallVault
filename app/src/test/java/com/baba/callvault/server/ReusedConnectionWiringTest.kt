/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.AdbShell
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G06-C (#212): the REAL launcher loop, with ADB mocked at its edges, asked what it does on attempt 0 for a reused and a fresh
 * connection. The probe replaces the shell wait for a live reused connection and moves the reconnect into the same attempt for a
 * dead one; a fresh connection keeps the shell wait. Each run ends at the first launch command (the stop fires there), so no
 * binder wait runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReusedConnectionWiringTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        LaunchProgress.stamp("test setup")
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        every { AdbShell.ensureConnected(any()) } returns true
        every { AdbShell.forceReconnect(any()) } returns true
        every { AdbShell.waitForShellReady(any(), any()) } returns true
        every { AdbShell.openShell(any(), any()) } throws IllegalStateException("no shell in this test")
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        unmockkAll()
    }

    private fun locked(launch: LaunchContext, stop: () -> Boolean): Boolean {
        val m = RecorderServerLauncher::class.java.getDeclaredMethod(
            "ensureServerRunningLocked", Context::class.java, LaunchContext::class.java, Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return BringUpDeadline.withStop(stop) { m.invoke(RecorderServerLauncher, app, launch, 3_000L) as Boolean }
    }

    private val atFirstLaunch = { LaunchProgress.lastStep == "attempt 1: launch command sent" }

    @Test
    fun `a reused connection that answers goes straight to the launch without the shell wait`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        every { AdbShell.probeShell(any(), any()) } returns true
        locked(LaunchContext(BringUpCaller.OTHER), atFirstLaunch)
        verify(exactly = 1) { AdbShell.probeShell(any(), any()) }
        verify(exactly = 0) { AdbShell.waitForShellReady(any(), any()) }
        verify(exactly = 0) { AdbShell.forceReconnect(any()) }
        assertTrue(LaunchProgress.lastStep.contains("launch command sent"))
    }

    @Test
    fun `a dead reused connection is reconnected in the same attempt, then the shell is waited for`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        every { AdbShell.probeShell(any(), any()) } returns false
        locked(LaunchContext(BringUpCaller.OTHER), atFirstLaunch)
        verifyOrder {
            AdbShell.ensureConnected(any())
            AdbShell.probeShell(any(), any())
            AdbShell.probeShell(any(), any())
            AdbShell.forceReconnect(any())
            AdbShell.waitForShellReady(any(), any())
        }
        assertTrue(org.robolectric.shadows.ShadowLog.getLogs().any { it.msg.contains("the reused ADB connection did not answer the shell; reconnecting now") })
    }

    @Test
    fun `a slow live link that answers the re-probe is kept, with no reconnect`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        var n = 0
        every { AdbShell.probeShell(any(), any()) } answers { ++n >= 2 }
        locked(LaunchContext(BringUpCaller.OTHER), atFirstLaunch)
        verify(exactly = 2) { AdbShell.probeShell(any(), any()) }
        verify(exactly = 0) { AdbShell.forceReconnect(any()) }
        verify(exactly = 0) { AdbShell.waitForShellReady(any(), any()) }
    }

    /**
     * Best of [RUNS] runs of the real loop, timed from the start to the moment the launch command is first opened (the launcher's
     * own binder wait after it is not "added wait before the launch"). Any sleep on the probe path is in every run.
     */
    private fun bestMs(): Long = (1..RUNS).minOf {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        LaunchProgress.stamp("test setup")
        var openedAt = 0L
        every { AdbShell.openShell(any(), any()) } answers {
            if (openedAt == 0L) openedAt = System.nanoTime()
            throw IllegalStateException("no shell in this test")
        }
        val t0 = System.nanoTime()
        locked(LaunchContext(BringUpCaller.OTHER), atFirstLaunch)
        assertTrue("the launch command was never opened", openedAt != 0L)
        (openedAt - t0) / 1_000_000
    }

    @Test
    fun `a live reused link adds no sleep - the real loop reaches the launch command at once`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        every { AdbShell.probeShell(any(), any()) } returns true
        val ms = bestMs()
        assertTrue("added wait before the launch was $ms ms", ms < NO_SLEEP_BOUND_MS)
        verify(exactly = RUNS) { AdbShell.probeShell(any(), any()) }
    }

    @Test
    fun `a slow-then-live link adds no sleep - two probes, no reconnect, no shell wait`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        var n = 0
        every { AdbShell.probeShell(any(), any()) } answers { n++ % 2 == 1 }
        val ms = bestMs()
        assertTrue("added wait before the launch was $ms ms", ms < NO_SLEEP_BOUND_MS)
        verify(exactly = 0) { AdbShell.forceReconnect(any()) }
    }

    @Test
    fun `a dead link adds no sleep of its own - two probes and one reconnect, the settle lives inside the reconnect`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        every { AdbShell.probeShell(any(), any()) } returns false
        val ms = bestMs()
        assertTrue("added wait before the launch was $ms ms", ms < NO_SLEEP_BOUND_MS)
        verify(exactly = 2 * RUNS) { AdbShell.probeShell(any(), any()) }
        verify(exactly = RUNS) { AdbShell.forceReconnect(any()) }
        // no second attempt was started: the launch command of attempt 1 is where the run ends
        assertTrue(LaunchProgress.lastStep == "attempt 1: launch command sent")
    }

    @Test
    fun `the probes are capped at the pinned first and second caps`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        val caps = mutableListOf<Long>()
        every { AdbShell.probeShell(any(), any()) } answers { caps += secondArg<Long>(); false }
        locked(LaunchContext(BringUpCaller.OTHER), atFirstLaunch)
        assertTrue(caps == listOf(ReusedConnectionProbe.FIRST_PROBE_CAP_MS, ReusedConnectionProbe.SECOND_PROBE_CAP_MS))
    }

    @Test
    fun `a stop before the probe starts no probe and no reconnect`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        every { AdbShell.probeShell(any(), any()) } returns false
        val launch = LaunchContext(BringUpCaller.OTHER)
        val up = locked(launch) { true }
        assertFalse(up)
        verify(exactly = 0) { AdbShell.forceReconnect(any()) }
        verify(exactly = 0) { AdbShell.waitForShellReady(any(), any()) }
    }

    @Test
    fun `a fresh connection is not probed and keeps the shell wait`() {
        every { AdbShell.hasLiveConnection(any()) } returns false
        locked(LaunchContext(BringUpCaller.OTHER), atFirstLaunch)
        verify(exactly = 0) { AdbShell.probeShell(any(), any()) }
        verify(exactly = 1) { AdbShell.waitForShellReady(any(), any()) }
    }

    @Test
    fun `a failed reconnect waits for no shell in that attempt`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        every { AdbShell.probeShell(any(), any()) } returns false
        every { AdbShell.forceReconnect(any()) } returns false
        locked(LaunchContext(BringUpCaller.OTHER)) { false }
        verify(exactly = 0) { AdbShell.waitForShellReady(any(), any()) }
        // attempt 0's own reconnect, then the retries of attempts 1 and 2
        verify(exactly = 3) { AdbShell.forceReconnect(any()) }
    }

    @Test
    fun `a stop that arrives during the dead probe reconnects nothing`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        var probed = false
        every { AdbShell.probeShell(any(), any()) } answers { probed = true; false }
        val launch = LaunchContext(BringUpCaller.OTHER)
        val up = locked(launch) { probed }
        assertFalse(up)
        assertTrue(launch.stoppedByCall)
        verify(exactly = 0) { AdbShell.forceReconnect(any()) }
        verify(exactly = 0) { AdbShell.waitForShellReady(any(), any()) }
    }

    private companion object {
        const val NO_SLEEP_BOUND_MS = 300L
        const val RUNS = 3
    }
}
