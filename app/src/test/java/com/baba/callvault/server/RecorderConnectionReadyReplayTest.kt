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
import com.baba.callvault.services.recording.callwatch.CallWatchAdoption
import com.baba.callvault.services.recording.callwatch.CallWatchDecisions
import com.baba.callvault.wireRecorderReady
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #562: a recorder that delivers its binder BEFORE the application's onCreate (a provider is created first) found no hook, so its per-binder work
 * (the VoIP arm above all) never ran. These tests drive the real [RecorderConnection.onBinderReceived] with the hook null, as it is then, and wire the
 * hook the way onCreate does ([wireRecorderReady]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderConnectionReadyReplayTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private var savedConnected: (() -> Unit)? = null

    private fun recorder(): IRecorderService {
        val binder = mockk<IBinder>(relaxed = true)
        every { binder.isBinderAlive } returns true
        every { binder.pingBinder() } returns true
        val svc = mockk<IRecorderService>(relaxed = true)
        every { svc.asBinder() } returns binder
        every { svc.armVoipCapture() } returns true
        return svc
    }

    @Before fun setUp() {
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setVoipRecordingEnabled(true) // app calls on: the VoIP policy is wanted
        prefs.setCallWatchEnabled(false)
        mockkObject(RecorderBackend)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns true
        savedConnected = RecorderConnection.onConnected
        // The application had not reached its onCreate when the binder came: no hook yet.
        RecorderConnection.onDaemonReady = null
    }

    @After fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        RecorderConnection.onDaemonReady = null
        RecorderConnection.onConnected = savedConnected
        unmockkAll()
    }

    private fun awaitThread(name: String) {
        Thread.getAllStackTraces().keys.filter { it.name == name }.forEach { it.join(10_000) }
    }

    @Test fun `a recorder delivered before the hook is armed for VoIP once the application wires the hook`() {
        val svc = recorder()
        RecorderConnection.onBinderReceived(svc)
        val posted = mutableListOf<() -> Unit>()

        wireRecorderReady(app) { posted += it }
        posted.forEach { it() }
        awaitThread("cv-voip-rearm")

        verify(exactly = 1) { svc.armVoipCapture() }
    }

    @Test fun `the call watch is armed once for a recorder delivered before the hook`() {
        prefs.setCallWatchEnabled(true)
        mockkObject(CallWatchAdoption, CallWatchDecisions)
        every { CallWatchAdoption.run(any(), any(), any()) } just runs
        every { CallWatchDecisions.adoptAfterCall(any(), any(), any()) } just runs
        val svc = recorder()
        RecorderConnection.onBinderReceived(svc)
        val posted = mutableListOf<() -> Unit>()

        wireRecorderReady(app) { posted += it }
        posted.forEach { it() }
        awaitThread("cv-callwatch-arm")

        verify(exactly = 1) { CallWatchAdoption.run(any(), match { it === svc }, any()) }
    }

    @Test fun `a hook that throws does not stop onConnected, and the arrival is still accepted`() {
        var connected = 0
        RecorderConnection.onConnected = { connected++ }
        RecorderConnection.onDaemonReady = { error("the per-binder work failed") }
        val svc = recorder()

        val verdict = SuccessorArrival.handle(
            nonce = null, consume = { true }, busyReason = { null }, killOthers = {}, arm = { RecorderConnection.onBinderReceived(svc) }, refuse = {},
        )

        assertEquals(SuccessorArrival.Verdict.ORDINARY, verdict)
        assertEquals("onConnected still runs after a failing hook", 1, connected)
    }
}
