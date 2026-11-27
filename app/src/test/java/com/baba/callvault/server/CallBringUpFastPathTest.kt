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
import com.baba.callvault.services.recording.PostStartWork
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** W3-G06 §2.3 / §2.9 / §8: every row of the call bring-up, the one-host ordering (H6), and the post-start work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallBringUpFastPathTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var ensures = 0

    private fun binder(alive: Boolean): IBinder = mockk(relaxed = true) { every { isBinderAlive } returns alive }
    private fun recorder(b: IBinder): IRecorderService = mockk(relaxed = true) { every { asBinder() } returns b }

    @Before
    fun setUp() {
        RecorderConnection.forceClear("test setup")
        StaleClearMemo.clear()
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        mockkObject(RecorderBackend)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } answers { ensures++; true }
        mockkObject(RecorderServerLauncher)
        every { RecorderServerLauncher.applyWdPolicyAfterStart(any()) } just runs
        PostStartWork.runInline = true
    }

    @After
    fun tearDown() {
        PostStartWork.runInline = false
        RecorderConnection.forceClear("test teardown")
        StaleClearMemo.clear()
        unmockkAll()
    }

    @Test
    fun `row 3 - a live host a finished clear ran on, no run in flight - FAST, no bring-up, post-start work after the start`() {
        val b = binder(true)
        RecorderConnection.onBinderReceived(recorder(b))
        StaleClearMemo.noteCleared(b)
        assertEquals(CallBringUp.Outcome.FAST, CallBringUp.ensure(app) { false })
        assertEquals(0, ensures)
        CallBringUp.afterStart(app)
        verify(exactly = 1) { RecorderServerLauncher.applyWdPolicyAfterStart(any()) }
    }

    @Test
    fun `row 2 - a hand-over binder no clear ran on takes today's path (H6 e)`() {
        RecorderConnection.onBinderReceived(recorder(binder(true)))
        StaleClearMemo.noteCleared(binder(true)) // another binder
        assertEquals(CallBringUp.Outcome.BROUGHT_UP, CallBringUp.ensure(app) { false })
        assertEquals(1, ensures)
        CallBringUp.afterStart(app)
        verify(exactly = 0) { RecorderServerLauncher.applyWdPolicyAfterStart(any()) }
    }

    @Test
    fun `row 2 - a present but dead binder is dropped before today's path`() {
        val b = binder(false)
        RecorderConnection.onBinderReceived(recorder(b))
        StaleClearMemo.noteCleared(b)
        assertEquals(CallBringUp.Outcome.BROUGHT_UP, CallBringUp.ensure(app) { false })
        assertFalse(RecorderConnection.isConnected)
        assertEquals(1, ensures)
    }

    @Test
    fun `row 2 - Shizuku mode keeps today's path`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        val b = binder(true)
        RecorderConnection.onBinderReceived(recorder(b))
        StaleClearMemo.noteCleared(b)
        assertEquals(CallBringUp.Outcome.BROUGHT_UP, CallBringUp.ensure(app) { false })
    }

    @Test
    fun `row 1 - a stopped call does nothing`() {
        assertEquals(CallBringUp.Outcome.CANCELLED, CallBringUp.ensure(app) { true })
        assertEquals(0, ensures)
    }

    @Test
    fun `row 3 needs every fact - a run in flight joins instead (H6 d)`() {
        val f = CallBringUp.Facts(standalone = true, held = binder(true), alive = true, cleared = true, runInFlight = false)
        assertTrue(CallBringUp.mayGoFast(f))
        assertFalse(CallBringUp.mayGoFast(f.copy(runInFlight = true)))
        assertFalse(CallBringUp.mayGoFast(f.copy(cleared = false)))
        assertFalse(CallBringUp.mayGoFast(f.copy(alive = false)))
        assertFalse(CallBringUp.mayGoFast(f.copy(held = null)))
        assertFalse(CallBringUp.mayGoFast(f.copy(standalone = false)))
    }

    @Test
    fun `post-start work is coalesced - a second request while one runs folds into it`() {
        PostStartWork.runInline = true
        var nested = 0
        every { RecorderServerLauncher.applyWdPolicyAfterStart(any()) } answers { if (nested++ == 0) PostStartWork.schedule(app) }
        PostStartWork.schedule(app)
        verify(exactly = 1) { RecorderServerLauncher.applyWdPolicyAfterStart(any()) }
    }
}
