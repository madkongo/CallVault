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

    private var threadsBefore: Set<Thread> = emptySet()

    @Before fun setUp() {
        threadsBefore = Thread.getAllStackTraces().keys.toSet()
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setVoipRecordingEnabled(true)
        mockkObject(RecorderBackend)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns true
    }

    @After fun tearDown() {
        // The real hook starts its own threads (call-watch arm, bounded host reads, the battery pass); none may outlive the test and write into the next one.
        Thread.getAllStackTraces().keys.filter { it !in threadsBefore && it.name.startsWith("cv-") }.forEach { it.join(10_000) }
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
        // The real hook stamps the fresh-binder time; a later test in this JVM must not read it as its own recorder's arrival.
        com.baba.callvault.services.recording.VoipStartRecovery.resetFreshBinderForTest()
        // The real hook writes always-on lines on the shared writer thread; leave its queues empty for the next test.
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.resetForTest()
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

    @Test fun `the work talks to the recorder it was made for, not to whichever is held`() {
        val held = recorder()
        val older = recorder()
        RecorderConnection.onBinderReceived(held)
        awaitThread("cv-voip-rearm")
        io.mockk.clearMocks(held, answers = false, recordedCalls = true)

        com.baba.callvault.onDaemonReady(app, RecorderConnection.ReadyRecord(older, arrivedAt = 0L, byHandover = false))

        verify(exactly = 1) { older.setDiagnosticsEnabled(any()) }
        verify(exactly = 0) { held.setDiagnosticsEnabled(any()) }
    }

    @Test fun `a step that fails at every delivery is told once, in the always-on log`() {
        mockkObject(com.baba.callvault.system.diagnostics.CallEndLog)
        val lines = mutableListOf<com.baba.callvault.utils.safelog.SafeLine>()
        every { com.baba.callvault.system.diagnostics.CallEndLog.record(any(), capture(lines)) } returns Unit
        mockkObject(com.baba.callvault.integrations.adb.TrustJoinWiring)
        every { com.baba.callvault.integrations.adb.TrustJoinWiring.connected(any()) } throws IllegalStateException("trust join")

        RecorderConnection.onBinderReceived(recorder())
        RecorderConnection.onBinderReceived(recorder())

        val told = lines.filter { it.template == com.baba.callvault.utils.safelog.templates.CallEndLines.RC_READY_STEP_FAILED }
        org.junit.Assert.assertEquals(1, told.size)
        org.junit.Assert.assertTrue(told.single().render(), told.single().render().contains("TRUST_JOIN"))
    }

    // BabApps #562 round 2, fix 3: only a recorder that was not armed is stamped as "came up now" on a replay; a live delivery always is.
    private fun deliver(answer: String?, replayed: Boolean): Boolean {
        com.baba.callvault.services.recording.VoipStartRecovery.resetFreshBinderForTest()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(60))
        val svc = recorder()
        every { svc.diagnosticDump(com.baba.callvault.server.VoipAudioPolicy.ARMED_DUMP_KEY, null) } returns answer
        val rec = RecorderConnection.ReadyRecord(svc, arrivedAt = 0L, byHandover = false).also { it.replayed = replayed }
        com.baba.callvault.onDaemonReady(app, rec)
        awaitThread("cv-voip-rearm")
        return com.baba.callvault.services.recording.VoipStartRecovery.isLateStart(episode = 1, callDetectedAtMs = 1L)
    }

    @Test fun `a replay of a recorder that was already armed leaves no late mark`() = org.junit.Assert.assertFalse(deliver("1", replayed = true))
    @Test fun `a replay of a recorder that was not armed leaves a late mark`() = org.junit.Assert.assertTrue(deliver("0", replayed = true))
    @Test fun `a replay of a recorder that cannot say keeps today's late mark`() = org.junit.Assert.assertTrue(deliver(null, replayed = true))
    @Test fun `a live delivery is stamped without asking`() = org.junit.Assert.assertTrue(deliver("1", replayed = false))
}
