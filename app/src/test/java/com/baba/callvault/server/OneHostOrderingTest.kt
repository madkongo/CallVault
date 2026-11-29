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
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W3-G06 §2.3 H6 (the riskiest decision): the fast path's memo is set ONLY by a finished clear on that very binder, through the real
 * standalone run; a binder that arrives later (a hand-over, a successor) is not memoised, so it takes the locked path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OneHostOrderingTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun recorder(): IRecorderService {
        val b = mockk<IBinder>(relaxed = true) { every { isBinderAlive } returns true }
        return mockk(relaxed = true) { every { asBinder() } returns b; every { diagnosticDump(any(), any()) } returns "" }
    }

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        StaleClearMemo.clear()
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        StaleClearMemo.clear()
        unmockkAll()
    }

    @Test
    fun `a finished clear memoises the host it ran on, and only that host`() {
        val first = recorder()
        mockkObject(RecorderServerLauncher)
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers { RecorderConnection.onBinderReceived(first); true }
        assertTrue(RecorderBackend.ensureRunning(app))
        assertTrue("the clear on this host finished", StaleClearMemo.isClearedHost(first.asBinder()))

        // A successor or hand-over binder replaces it: never cleared, so it is not fast.
        val handedOver = recorder()
        RecorderConnection.onBinderReceived(handedOver)
        assertFalse(StaleClearMemo.isClearedHost(handedOver.asBinder()))
    }

    @Test
    fun `a clear that never answered memoises nothing`() {
        val r = recorder()
        every { r.killStaleRecorders() } answers { Thread.sleep(10_000) }
        mockkObject(RecorderServerLauncher)
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers { RecorderConnection.onBinderReceived(r); true }
        RecorderBackend.ensureRunning(app)
        assertFalse(StaleClearMemo.isClearedHost(r.asBinder()))
    }
}
