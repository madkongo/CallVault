/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.services.recording.KeepAliveRetry
import com.baba.callvault.services.recording.VoipCaptureController
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Sweep M1 (G05-B): a keep-alive start skipped while a mode switch holds its lease relied on "the switch starts it at its end". The
 * gate refusal and the pre-flight exits never did. Now every exit of the transaction pays a skipped start once, for the mode then in
 * effect, and logs it; no 3-minute retry is queued (KeepAliveStartDuringSwitchTest), and a switch whose own start already ran does not
 * start it twice. Through [ModeSwitchRunner.request] and the real transaction; the skipped start is a real
 * [DaemonKeepAliveService.startOnce] made during the gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwitchEndKeepAliveMakeUpTest {

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private val skipNow = AtomicBoolean(false)
    private val skipped = AtomicBoolean(false)

    @Before
    fun setUp() {
        ModeSwitchRunner.resetForTest()
        ModeSwitchRunner.execute = { r -> Thread(r, "test-switch").apply { start(); join(60_000) } }
        BoundedCall.forgetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
        mockkObject(ShizukuBackend, CallActivity, DaemonKeepAliveService.Companion, RecorderBackend, AdbShell, VoipCaptureController, KeepAliveRetry)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuBackend.hasPermission() } returns true
        every { ShizukuBackend.isInstalled(any()) } returns true
        every { ShizukuBackend.requestPermission() } just runs
        every { CallActivity.isActive(any<Context>()) } returns false
        every { CallActivity.deviceCallStillUp(any()) } returns false
        // The switch's own starts run for real (they pay the debt in startOnce); stop is faked.
        every { DaemonKeepAliveService.stop(any()) } just runs
        every { AdbShell.isOwnLoopbackListenerOpen(any()) } returns false
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns false
        prefs.setRecordingState(RecordingState.ACTIVE)
        prefs.setVoipRecordingEnabled(false)
        prefs.setAdbPaired(true)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        ModeSwitchRunner.resetForTest()
        unmockkAll()
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setAdbPaired(false)
    }

    /** Some other starter (an alarm, the retry, app start) tries the keep-alive while the switch holds its lease. */
    private fun skipDuringTheSwitch() {
        if (skipNow.getAndSet(false)) skipped.set(!DaemonKeepAliveService.startOnce(app, retryAttempt = 0))
    }

    private fun host(recording: () -> Boolean): IRecorderService {
        val binder = mockk<IBinder>(relaxed = true) { every { isBinderAlive } returns true }
        return mockk(relaxed = true) {
            every { asBinder() } returns binder
            every { isRecording } answers { skipDuringTheSwitch(); recording() }
        }
    }

    private fun serving(mode: PrivilegedMode, recording: () -> Boolean = { false }) {
        prefs.setPrivilegedMode(mode)
        RecorderConnection.onBinderReceived(host(recording))
    }

    private fun outcome() = (ModeSwitchRunner.state.value as SwitchState.Finished).outcome.result
    private fun timeline() = UsbDebuggingEvents.readForReport(app).orEmpty()

    @Test
    fun `a start skipped during a switch refused at the gate is made up once at its end, with no retry queued`() {
        serving(PrivilegedMode.SHIZUKU, recording = { true })
        skipNow.set(true)

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertTrue("the start really was skipped by the lease", skipped.get())
        assertEquals(ModeSwitchResult.RefusedCall, outcome())
        verify(exactly = 1) { DaemonKeepAliveService.start(any(), true) }
        verify(exactly = 0) { KeepAliveRetry.schedule(any(), any(), any(), any()) }
        assertTrue(timeline(), timeline().contains("keep-alive start skipped during the switch; starting it now"))
    }

    @Test
    fun `a start skipped during a switch that ends at the Shizuku pre-flight is made up once`() {
        serving(PrivilegedMode.STANDALONE)
        every { ShizukuBackend.isRunning() } answers { skipDuringTheSwitch(); false }
        skipNow.set(true)

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertTrue(skipped.get())
        assertEquals(ModeSwitchResult.ShizukuNotRunning, outcome())
        verify(exactly = 1) { DaemonKeepAliveService.start(any(), true) }
    }

    @Test
    fun `a start skipped during a switch that stops to ask about pairing is made up once`() {
        serving(PrivilegedMode.SHIZUKU)
        prefs.setAdbPaired(false)
        skipNow.set(true)

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertTrue(skipped.get())
        assertTrue(ModeSwitchRunner.state.value is SwitchState.AskingNotPaired)
        verify(exactly = 1) { DaemonKeepAliveService.start(any(), true) }
    }

    @Test
    fun `an abort at the teardown, whose own start already ran, starts the keep-alive only once`() {
        var reads = 0
        serving(PrivilegedMode.SHIZUKU, recording = { reads++ > 0 })
        skipNow.set(true)

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertTrue(skipped.get())
        assertEquals(ModeSwitchResult.RefusedCall, outcome())
        verify(exactly = 1) { DaemonKeepAliveService.start(any(), true) }
    }

    @Test
    fun `nothing skipped means nothing owed, and a paid debt is not paid again by the next switch`() {
        serving(PrivilegedMode.SHIZUKU, recording = { true })

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)
        verify(exactly = 0) { DaemonKeepAliveService.start(any(), true) }

        skipNow.set(true)
        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)
        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        verify(exactly = 1) { DaemonKeepAliveService.start(any(), true) }
        assertFalse(ModeSwitchRunner.isSwitchRunning())
    }

    // ---- round 2 (rv-g05b-r1 general M-1, Kotlin LOW 1) ----

    @Test
    fun `a start that read no switch and then meets one starting either starts or owes, never neither`() {
        val base = 7_000_000L
        ModeSwitchRunner.clock = { base }
        ModeSwitchRunner.enterPhase(app, 9, SwitchPhase.TEARDOWN, PrivilegedMode.STANDALONE, 10_000L)
        // The first lease read sees no switch (expired), every later one sees the switch that just began.
        val reads = java.util.concurrent.atomic.AtomicInteger(0)
        ModeSwitchRunner.clock = { if (reads.getAndIncrement() == 0) base + 20_000L else base }

        val started = DaemonKeepAliveService.startOnce(app, retryAttempt = 0)

        assertTrue("skipped with no debt: the keep-alive would stay down", started || ModeSwitchRunner.takeOwedKeepAliveStart())
    }

    @Test
    fun `a switch job that cannot be started still makes up a start skipped in its window`() {
        serving(PrivilegedMode.SHIZUKU)
        mockkObject(com.baba.callvault.integrations.adb.SwitchLog)
        ModeSwitchRunner.execute = {
            skipNow.set(true)
            skipDuringTheSwitch()
            throw java.util.concurrent.RejectedExecutionException("test: no executor")
        }

        assertFalse(ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE))

        assertTrue(skipped.get())
        verify(exactly = 1) { DaemonKeepAliveService.start(any(), true) }
        // request() runs on the main looper here, where SwitchLog hands the file append to IO: check the line was asked for.
        verify { com.baba.callvault.integrations.adb.SwitchLog.line(any(), match<com.baba.callvault.utils.safelog.SafeLine> { it.render().contains("keep-alive start skipped during the switch; starting it now") }) }
        assertFalse(ModeSwitchRunner.isSwitchRunning())
    }

    @Test
    fun `a make-up whose log line throws still publishes the switch's end`() {
        serving(PrivilegedMode.SHIZUKU, recording = { true })
        mockkObject(com.baba.callvault.integrations.adb.SwitchLog)
        every { com.baba.callvault.integrations.adb.SwitchLog.line(any(), match<com.baba.callvault.utils.safelog.SafeLine> { it.render().contains("starting it now") }) } throws IllegalStateException("test")
        skipNow.set(true)

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertTrue("the toggle must not stay disabled", ModeSwitchRunner.state.value is SwitchState.Finished)
    }
}
