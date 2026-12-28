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
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.services.recording.VoipCaptureController
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
 * The switch as one transaction, through [ModeSwitchRunner.request] and the real [RecorderBackend.completeSwitch] / teardown / restore
 * (W3-G05 §2.1 N2-039, §2.3 pre-flight, §14.1 gate and teardown, §14.2 restore and ask, §15.2 bounds, §15.4 R2-M1, §3.5 N2-071).
 * Only the edges are faked: the host binder, Shizuku's status, the call signals, the keep-alive's start/stop, and `ensureRunning`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModeSwitchTransactionTest {

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private val callUp = AtomicBoolean(false)
    private val release = CountDownLatch(1)
    private val bringUps = java.util.Collections.synchronizedList(mutableListOf<PrivilegedMode>())

    /** What `ensureRunning` does in each mode: deliver a host (true) or nothing (false). */
    private var shizukuUp: () -> Boolean = { false }
    private var builtInUp: () -> Boolean = { true }

    @Before
    fun setUp() {
        com.baba.callvault.server.ShizukuStatusRead.forgetForTest() // the status cache must not carry the last test's answer
        ModeSwitchRunner.resetForTest()
        // Each transaction on its own thread (as production, off the main looper), joined, so a test reads the end state.
        ModeSwitchRunner.execute = { r -> Thread(r, "test-switch").apply { start(); join(60_000) } }
        BoundedCall.forgetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        mockkObject(ShizukuBackend, CallActivity, DaemonKeepAliveService.Companion, RecorderBackend, AdbShell, VoipCaptureController, RecorderServerLauncher)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuBackend.hasPermission() } returns true
        every { ShizukuBackend.isInstalled(any()) } returns true
        every { ShizukuBackend.requestPermission() } just runs
        every { ShizukuBackend.stop(any()) } answers { RecorderConnection.onBinderDied() }
        every { CallActivity.isActive(any<Context>()) } answers { callUp.get() }
        every { CallActivity.deviceCallStillUp(any()) } answers { callUp.get() }
        every { DaemonKeepAliveService.start(any(), any()) } just runs
        every { DaemonKeepAliveService.stop(any()) } just runs
        every { AdbShell.isOwnLoopbackListenerOpen(any()) } returns false
        every { RecorderBackend.ensureRunning(any(), any(), any()) } answers {
            val mode = AppPreferences(app).getPrivilegedMode()
            bringUps += mode
            if (mode.needsShizuku) shizukuUp() else builtInUp()
        }
        prefs.setVoipRecordingEnabled(false)
        prefs.setAdbPaired(true)
        SwitchBringUp.shizukuAnswerWaitMs = ShizukuBinding.ANSWER_TIMEOUT_MS
        SwitchBringUp.builtinWaitMs = SwitchBringUp.BUILTIN_WAIT_MS
    }

    @After
    fun tearDown() {
        release.countDown()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        RecorderBackend.shizukuLockWaitMs = 40_000L
        ModeSwitchRunner.resetForTest()
        unmockkAll()
    }

    /** A live host whose destroy() really ends it (its binder dies), like a real recorder. */
    private fun host(recording: () -> Boolean = { false }, destroy: () -> Unit = {}): IRecorderService {
        val alive = AtomicBoolean(true)
        val binder = mockk<IBinder>(relaxed = true) { every { isBinderAlive } answers { alive.get() } }
        return mockk(relaxed = true) {
            every { asBinder() } returns binder
            every { isRecording } answers { recording() }
            every { this@mockk.destroy() } answers { destroy(); alive.set(false); RecorderConnection.onBinderDied() }
        }
    }

    private fun serving(mode: PrivilegedMode, h: IRecorderService = host()): IRecorderService {
        prefs.setPrivilegedMode(mode)
        RecorderConnection.onBinderReceived(h)
        return h
    }

    private fun finished(): SwitchState.Finished = ModeSwitchRunner.state.value as SwitchState.Finished
    private fun timeline() = UsbDebuggingEvents.readForReport(app).orEmpty()

    // ---- N2-039: one switch at a time, owned by the process ----

    @Test
    fun `a second request while one runs is refused and starts nothing`() {
        val queued = mutableListOf<Runnable>()
        ModeSwitchRunner.execute = { queued += it }
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)

        assertTrue(ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU))
        assertFalse(ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU))

        assertEquals(1, queued.size)
        assertTrue(ModeSwitchRunner.state.value is SwitchState.Running)
    }

    @Test
    fun `an acknowledgement for an older switch leaves a newer answer on screen`() {
        serving(PrivilegedMode.STANDALONE)
        shizukuUp = { RecorderConnection.onBinderReceived(host()); true }
        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)
        val first = finished().id
        ModeSwitchRunner.acknowledge(first)
        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)
        val second = finished()

        ModeSwitchRunner.acknowledge(first)

        assertEquals(second, ModeSwitchRunner.state.value)
    }

    // ---- N2-012 / §14.1: the gate, and the check inside the teardown ----

    @Test
    fun `leaving Shizuku while its host records a call changes nothing`() {
        val h = serving(PrivilegedMode.SHIZUKU, host(recording = { true }))

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertEquals(ModeSwitchResult.RefusedCall, finished().outcome.result)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
        verify(exactly = 0) { h.destroy() }
        verify(exactly = 0) { DaemonKeepAliveService.stop(any()) }
    }

    @Test
    fun `a recording that starts while the switch waits for the Shizuku lock aborts the teardown`() {
        var reads = 0
        val h = serving(PrivilegedMode.SHIZUKU, host(recording = { reads++ > 0 }))

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertEquals(ModeSwitchResult.RefusedCall, finished().outcome.result)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
        verify(exactly = 0) { h.destroy() }
        verify(exactly = 0) { ShizukuBackend.stop(any()) }
        verify { DaemonKeepAliveService.start(any(), true) }
        assertTrue(timeline(), timeline().contains("aborted at teardown (REFUSED_CALL)"))
    }

    @Test
    fun `the built-in daemon is not destroyed when it starts recording before the teardown`() {
        var reads = 0
        val h = serving(PrivilegedMode.STANDALONE, host(recording = { reads++ > 0 }))

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertEquals(ModeSwitchResult.RefusedCall, finished().outcome.result)
        assertEquals(PrivilegedMode.STANDALONE, prefs.getPrivilegedMode())
        verify(exactly = 0) { h.destroy() }
    }

    @Test
    fun `a Shizuku lock that is never free aborts instead of writing the mode`() {
        serving(PrivilegedMode.SHIZUKU)
        RecorderBackend.shizukuLockWaitMs = 100L
        val holding = CountDownLatch(1)
        every { ShizukuBackend.stop(any()) } answers { holding.countDown(); release.await(5, TimeUnit.SECONDS); Unit }
        val holder = Thread { RecorderBackend.retireShizukuService(com.baba.callvault.server.TestDropReason.R, timeoutMs = 0, host = null) }.apply { start() }
        assertTrue(holding.await(5, TimeUnit.SECONDS))

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertEquals(ModeSwitchResult.RefusedBusy, finished().outcome.result)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
        release.countDown()
        holder.join(5_000)
    }

    @Test
    fun `a destroy that never answers ends the switch within its bound, aborted, and the keep-alive comes back`() {
        val h = serving(PrivilegedMode.SHIZUKU, host(destroy = { release.await(30, TimeUnit.SECONDS) }))
        val started = System.nanoTime()

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertTrue((System.nanoTime() - started) / 1_000_000 < 8_000)
        assertEquals(ModeSwitchResult.OldRecorderDidNotStop, finished().outcome.result)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
        verify { ShizukuBackend.stop(true) }
        verify { DaemonKeepAliveService.start(any(), true) }
        assertFalse(ModeSwitchRunner.isSwitchRunning())
        verify(exactly = 1) { h.destroy() }
    }

    // ---- §2.3 pre-flight ----

    @Test
    fun `Shizuku not running - nothing is torn down and the mode stays`() {
        serving(PrivilegedMode.STANDALONE)
        every { ShizukuBackend.isRunning() } returns false

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertEquals(ModeSwitchResult.ShizukuNotRunning, finished().outcome.result)
        assertEquals(PrivilegedMode.STANDALONE, prefs.getPrivilegedMode())
        verify(exactly = 0) { DaemonKeepAliveService.stop(any()) }
    }

    @Test
    fun `Shizuku without permission - its prompt is shown and nothing changes`() {
        serving(PrivilegedMode.STANDALONE)
        every { ShizukuBackend.hasPermission() } returns false

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertEquals(ModeSwitchResult.ShizukuNotPermitted, finished().outcome.result)
        verify { ShizukuBackend.requestPermission() }
        assertEquals(PrivilegedMode.STANDALONE, prefs.getPrivilegedMode())
    }

    @Test
    fun `unpaired built-in asks before anything is torn down, and staying changes nothing`() {
        val h = serving(PrivilegedMode.SHIZUKU)
        prefs.setAdbPaired(false)

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)
        val asked = ModeSwitchRunner.state.value as SwitchState.AskingNotPaired
        ModeSwitchRunner.answerNotPaired(app, asked.id, proceed = false)

        assertEquals(null, ModeSwitchRunner.state.value)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
        verify(exactly = 0) { h.destroy() }
        verify(exactly = 0) { DaemonKeepAliveService.stop(any()) }
    }

    // ---- §14.2 restore and ask ----

    @Test
    fun `a call starts mid-switch and the Shizuku bind never answers - built-in is restored, then asked`() {
        serving(PrivilegedMode.STANDALONE)
        shizukuUp = { callUp.set(true); false }

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        val asked = ModeSwitchRunner.state.value as SwitchState.AskingAfterFailure
        assertEquals(PrivilegedMode.STANDALONE, prefs.getPrivilegedMode())
        assertTrue(asked.sourceUp)
        assertEquals(listOf(PrivilegedMode.SHIZUKU, PrivilegedMode.STANDALONE), bringUps.toList())
        // The switch waits the binding's own answer window (15 s), not the 10 s every other caller uses.
        verify { RecorderBackend.ensureRunning(any(), any(), ShizukuBinding.ANSWER_TIMEOUT_MS) }
        verify(atLeast = 2) { DaemonKeepAliveService.start(any(), true) }
        // No lock is held while asking: a new switch can start.
        assertFalse(ModeSwitchRunner.isSwitchRunning())
        ModeSwitchRunner.execute = { }
        assertTrue(ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU))
    }

    @Test
    fun `a late target recorder that is recording is kept, not torn down`() {
        serving(PrivilegedMode.STANDALONE)
        val late = host(recording = { true })
        shizukuUp = { RecorderConnection.onBinderReceived(late); false }

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertEquals(ModeSwitchResult.TargetLateRecording, finished().outcome.result)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
        verify(exactly = 0) { late.destroy() }
    }

    @Test
    fun `use anyway keeps the target down and says so`() {
        serving(PrivilegedMode.STANDALONE)
        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)
        val asked = ModeSwitchRunner.state.value as SwitchState.AskingAfterFailure

        ModeSwitchRunner.answerAfterFailure(app, asked.id, AfterFailureChoice.USE_ANYWAY)

        assertEquals(ModeSwitchResult.TargetDown, finished().outcome.result)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
    }

    @Test
    fun `nothing was serving before - the target is kept and its cause shown, no restore`() {
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
        assertEquals(listOf(PrivilegedMode.SHIZUKU), bringUps.toList())
        assertTrue(ModeSwitchRunner.state.value is SwitchState.Finished)
    }

    @Test
    fun `R2-M1 - a call that starts during the built-in launch ends the wait at once and restores Shizuku`() {
        serving(PrivilegedMode.SHIZUKU)
        builtInUp = { callUp.set(true); release.await(60, TimeUnit.SECONDS); false }
        shizukuUp = { RecorderConnection.onBinderReceived(host()); true }
        val started = System.nanoTime()

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000)
        val asked = ModeSwitchRunner.state.value as SwitchState.AskingAfterFailure
        assertEquals("CALL_STARTED", asked.cause.code)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
        assertTrue(asked.sourceUp)
    }

    @Test
    fun `a VoIP arm that does not answer within 5 s restores, with its own cause`() {
        serving(PrivilegedMode.STANDALONE)
        prefs.setVoipRecordingEnabled(true)
        shizukuUp = { RecorderConnection.onBinderReceived(host()); true }
        every { VoipCaptureController.sync(any(), any()) } answers {
            if (AppPreferences(app).getPrivilegedMode().needsShizuku) release.await(30, TimeUnit.SECONDS)
            true
        }

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        val asked = ModeSwitchRunner.state.value as SwitchState.AskingAfterFailure
        assertEquals(RecorderBackend.VOIP_NO_ANSWER, asked.cause.code)
        assertEquals(PrivilegedMode.STANDALONE, prefs.getPrivilegedMode())
    }

    @Test
    fun `a throw inside the switch ends it, resets the lease and brings the keep-alive back`() {
        serving(PrivilegedMode.STANDALONE)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } throws IllegalStateException("boom")

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertEquals(ModeSwitchResult.RecorderDidNotStart, finished().outcome.result)
        assertFalse(ModeSwitchRunner.isSwitchRunning())
        verify { DaemonKeepAliveService.start(any(), true) }
    }

    // ---- N2-071 ----

    @Test
    fun `entering Shizuku with our off-Wi-Fi listener open says so in the dialog and the timeline`() {
        serving(PrivilegedMode.STANDALONE)
        every { AdbShell.isOwnLoopbackListenerOpen(any()) } returns true
        shizukuUp = { RecorderConnection.onBinderReceived(host()); true }

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertTrue(finished().outcome.result.isReady)
        assertTrue(finished().outcome.listenerLeftOpen)
        assertTrue(timeline(), timeline().contains("our off-Wi-Fi listener is open"))
    }

    // ---- round 2 ----

    @Test
    fun `M1 - a built-in daemon whose destroy never answers is ended by pid and dropped, so the next switch is not stuck`() {
        val wedged = host(recording = { release.await(30, TimeUnit.SECONDS); false }, destroy = { release.await(30, TimeUnit.SECONDS) })
        serving(PrivilegedMode.STANDALONE, wedged)
        // The phone positively says no call, so the gate passes the silent host (§14.1 row 4). The kill ends the process: the hung calls return.
        every { RecorderServerLauncher.clearStaleDaemonsForSwitch(any()) } answers { release.countDown(); true }

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertEquals(ModeSwitchResult.OldRecorderDidNotStop, finished().outcome.result)
        verify { RecorderServerLauncher.clearStaleDaemonsForSwitch(any()) }
        assertFalse("the wedged binder is dropped, so the keep-alive's start launches a fresh daemon", RecorderConnection.isConnected)
        verify { DaemonKeepAliveService.start(any(), true) }
        assertEquals(PrivilegedMode.STANDALONE, prefs.getPrivilegedMode())

        shizukuUp = { RecorderConnection.onBinderReceived(host()); true }
        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)
        assertTrue(finished().outcome.result.isReady)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
    }

    @Test
    fun `M1 - a wedged daemon the re-verified clear spares (a session is recording) is kept and nothing is said to restart`() {
        val wedged = host(destroy = { release.await(30, TimeUnit.SECONDS) })
        serving(PrivilegedMode.STANDALONE, wedged)
        every { RecorderServerLauncher.clearStaleDaemonsForSwitch(any()) } returns false

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertEquals(ModeSwitchResult.OldRecorderMayBeRecording, finished().outcome.result)
        assertTrue(RecorderConnection.isConnected)
    }

    @Test
    fun `if the job cannot be started, the switch is not left Running and the toggle is free`() {
        ModeSwitchRunner.execute = { throw java.util.concurrent.RejectedExecutionException("no thread") }
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)

        assertFalse(ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU))

        assertFalse(ModeSwitchRunner.state.value is SwitchState.Running)
        assertFalse(ModeSwitchRunner.isSwitchRunning())
    }

    @Test
    fun `a VoIP arm slot still held by an earlier hung arm is not a timeout - no restore`() {
        serving(PrivilegedMode.STANDALONE)
        prefs.setVoipRecordingEnabled(true)
        shizukuUp = { RecorderConnection.onBinderReceived(host()); true }
        every { VoipCaptureController.sync(any(), any()) } returns true
        val holding = CountDownLatch(1)
        val hung = Thread {
            BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.SWITCH_VOIP_ARM, 60_000) { holding.countDown(); release.await(30, TimeUnit.SECONDS); true }
        }.apply { start() }
        assertTrue(holding.await(5, TimeUnit.SECONDS))

        ModeSwitchRunner.request(app, PrivilegedMode.SHIZUKU)

        assertEquals(ModeSwitchResult.VoipNotArmed, finished().outcome.result)
        assertEquals(PrivilegedMode.SHIZUKU, prefs.getPrivilegedMode())
        release.countDown()
        hung.join(5_000)
    }

    @Test
    fun `an interrupt while the VoIP step waits out a busy slot skips the second arm and keeps the flag`() {
        prefs.setVoipRecordingEnabled(true)
        every { VoipCaptureController.sync(any(), any()) } returns true
        val holding = CountDownLatch(1)
        val hung = Thread {
            BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.SWITCH_VOIP_ARM, 60_000) { holding.countDown(); release.await(30, TimeUnit.SECONDS); true }
        }.apply { start() }
        assertTrue(holding.await(5, TimeUnit.SECONDS))

        Thread.currentThread().interrupt()
        val arm = try { SwitchBringUp.armVoip(app, connected = true) } finally { /* the flag is read below, then cleared */ }
        val flagKept = Thread.interrupted()

        assertTrue("the interrupt must reach whoever interrupted this thread", flagKept)
        assertFalse(arm.armed)
        assertFalse("an interrupt is not a recorder timeout, so no restore", arm.timedOut)
        verify(exactly = 0) { VoipCaptureController.sync(any(), any()) }
        release.countDown()
        hung.join(5_000)
    }

    @Test
    fun `L4 - once the teardown aborts, deliveries are judged against the mode the switch stays in`() {
        var reads = 0
        serving(PrivilegedMode.SHIZUKU, host(recording = { reads++ > 0 }))
        var verdictAtRestart: DeliveryVerdict? = null
        every { DaemonKeepAliveService.start(any(), true) } answers { verdictAtRestart = ModeSwitchRunner.shizukuDeliveryVerdict(true) }

        ModeSwitchRunner.request(app, PrivilegedMode.STANDALONE)

        assertEquals(ModeSwitchResult.RefusedCall, finished().outcome.result)
        assertEquals(DeliveryVerdict.ACCEPT, verdictAtRestart)
    }
}
