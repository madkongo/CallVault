/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G06-A (BabApps #436, #214, r1 M8): after a bring-up, the `ps` dump and the "clear other recorders" call to the host are
 * each bounded (2 s), so a host that does not answer cannot hold the call's start; a timeout is said as unknown.
 * Driven through the real [RecorderBackend.ensureRunning].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StaleClearBoundsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun recorder(configure: IRecorderService.() -> Unit): IRecorderService {
        val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
        return mockk(relaxed = true) { every { asBinder() } returns binder; configure() }
    }

    private fun bringUpWith(service: IRecorderService, launched: Boolean) {
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            secondArg<LaunchContext>().launchedThisRun = launched
            RecorderConnection.onBinderReceived(service)
            true
        }
    }

    /** Runs a bring-up on another thread; returns how long it took (fails past 6 s). */
    private fun timedBringUp(): Long {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val began = System.nanoTime()
            assertTrue(pool.submit<Boolean> { RecorderBackend.ensureRunning(app) }.get(6, TimeUnit.SECONDS))
            return (System.nanoTime() - began) / 1_000_000
        } finally {
            pool.shutdownNow()
        }
    }

    private fun timeline(): String = UsbDebuggingEvents.readForReport(app).orEmpty()

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        mockkObject(RecorderServerLauncher)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        unmockkAll()
        BoundedCall.forgetForTest()
    }

    @Test
    fun `a host that never answers the clear does not hold the bring-up, and the unknown is said`() {
        bringUpWith(recorder { every { killStaleRecorders() } answers { Thread.sleep(15_000) } }, launched = false)
        val took = timedBringUp()
        assertTrue("bounded at about 2 s, took $took ms", took < 4_000)
        assertTrue(timeline(), timeline().contains("clearing other recorder processes did not answer"))
    }

    @Test
    fun `a process list that never comes back does not hold the bring-up`() {
        bringUpWith(recorder { every { diagnosticDump("processes_times", null) } answers { Thread.sleep(15_000); "" } }, launched = true)
        val took = timedBringUp()
        assertTrue("bounded at about 2 s, took $took ms", took < 4_000)
        assertTrue(timeline(), timeline().contains("process list did not come back"))
    }

    @Test
    fun `the recorder's count of what it cleared and failed to clear reaches the always-on timeline`() {
        bringUpWith(recorder { every { diagnosticDump(StaleRecorderScan.DUMP_KEY, null) } returns "v1;cleared=2;failed=1" }, launched = false)
        timedBringUp()
        assertTrue(timeline(), timeline().contains("cleared 2 other recorder process(es), 1 could not be killed"))
    }

    @Test
    fun `a recorder whose scan was unknown is said as unknown`() {
        bringUpWith(recorder { every { diagnosticDump(StaleRecorderScan.DUMP_KEY, null) } returns "unknown:timed" }, launched = false)
        timedBringUp()
        assertTrue(timeline(), timeline().contains("the recorder could not tell which processes to clear"))
    }

    @Test
    fun `an ordinary clear with nothing to do adds no line`() {
        bringUpWith(recorder { every { diagnosticDump(StaleRecorderScan.DUMP_KEY, null) } returns "v1;cleared=0;failed=0" }, launched = false)
        timedBringUp()
        assertTrue(timeline(), !timeline().contains("other recorder process"))
    }

    // ---- round 2 ----

    @Test
    fun `entries the recorder could not read reach the timeline even when nothing was cleared`() {
        bringUpWith(recorder { every { diagnosticDump(StaleRecorderScan.DUMP_KEY, null) } returns "v1;cleared=0;failed=0;unreadable=3" }, launched = false)
        timedBringUp()
        assertTrue(timeline(), timeline().contains("3 process entries could not be read"))
    }

    @Test
    fun `an unknown answer that still counted kills says what was cleared before it stopped`() {
        assertEquals(
            "the recorder's clear stopped at its bound (timeout) after clearing 1 other recorder process(es), 0 could not be killed; the rest is unknown",
            StaleClearLine.describe("unknown:timeout;cleared=1;failed=0;unreadable=0"),
        )
        assertEquals(
            "the recorder could not tell which processes to clear (timeout); nothing was killed",
            StaleClearLine.describe("unknown:timeout;cleared=0;failed=0;unreadable=0"),
        )
        assertEquals("the recorder could not tell which processes to clear (busy); nothing was killed", StaleClearLine.describe("unknown:busy"))
    }

    @Test
    fun `the old two-field answer is still read`() {
        assertEquals(null, StaleClearLine.describe("v1;cleared=0;failed=0"))
        assertEquals("cleared 1 other recorder process(es), 0 could not be killed", StaleClearLine.describe("v1;cleared=1;failed=0"))
        assertEquals("2 process entries could not be read", StaleClearLine.describe("v1;cleared=0;failed=0;unreadable=2"))
        assertEquals("cleared 1 other recorder process(es), 1 could not be killed; 2 process entries could not be read", StaleClearLine.describe("v1;cleared=1;failed=1;unreadable=2"))
    }

    @Test
    fun `in Shizuku mode a host that never answers the clear does not hold the start, and it is said always-on`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        val host = recorder {
            every { hostApkPath() } returns app.applicationInfo.sourceDir
            every { killStaleRecorders() } answers { Thread.sleep(15_000) }
        }
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuBackend.hasPermission() } returns true
        every { ShizukuBackend.isInstalled(any()) } returns true
        every { ShizukuBackend.start() } answers { RecorderConnection.onBinderReceived(host); ShizukuStart.Bound(fresh = true) }
        val took = timedBringUp()
        assertTrue("bounded at about 2 s, took $took ms", took < 4_000)
        assertTrue(timeline(), timeline().contains("Shizuku recorder start: clearing other recorder processes did not answer"))
    }
}
