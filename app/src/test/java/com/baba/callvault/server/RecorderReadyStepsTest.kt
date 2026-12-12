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
import com.baba.callvault.services.recording.callwatch.CallWatchArming
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #562 round 2: the per-binder work is ONE run per delivery, so a step that throws must never take the VoIP re-arm (or the hand-over step) with it:
 * a recorder left unarmed stays unarmed for its whole life. The real hook, installed by the unit-test application, runs for a real delivery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderReadyStepsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)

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
        prefs.setVoipRecordingEnabled(true)
        mockkObject(RecorderBackend)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns true
    }

    @After fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
    }

    private fun awaitThread(name: String) {
        Thread.getAllStackTraces().keys.filter { it.name == name }.forEach { it.join(10_000) }
    }

    @Test fun `a call-watch step that throws does not leave the recorder unarmed for VoIP`() {
        mockkObject(CallWatchArming)
        every { CallWatchArming.onDaemonReady(any(), any()) } throws IllegalStateException("call watch")
        val svc = recorder()

        RecorderConnection.onBinderReceived(svc)
        awaitThread("cv-voip-rearm")

        verify(exactly = 1) { svc.armVoipCapture() }
    }

    @Test fun `a trust-join step that throws does not leave the recorder unarmed for VoIP`() {
        mockkObject(com.baba.callvault.integrations.adb.TrustJoinWiring)
        every { com.baba.callvault.integrations.adb.TrustJoinWiring.connected(any()) } throws IllegalStateException("trust join")
        val svc = recorder()

        RecorderConnection.onBinderReceived(svc)
        awaitThread("cv-voip-rearm")

        verify(exactly = 1) { svc.armVoipCapture() }
    }

    @Test fun `a step before the hand-over step that throws does not skip the hand-over step`() {
        mockkObject(com.baba.callvault.services.recording.WifiJoinWatch)
        every { com.baba.callvault.services.recording.WifiJoinWatch.sync(any()) } throws IllegalStateException("wifi watch")
        mockkObject(SideloadHandoverWiring)
        every { SideloadHandoverWiring.onDaemonReady(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns Unit
        val svc = recorder()

        RecorderConnection.onBinderReceived(svc)
        awaitThread("cv-voip-rearm")

        verify(exactly = 1) { SideloadHandoverWiring.onDaemonReady(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }
}
