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
import com.baba.callvault.services.recording.DeathStreakLine
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
 * G06-D r1 (#277, #366): the diagnosis after a standalone run, driven through the real [RecorderBackend.ensureRunning]. The call/non-call
 * decision is made on the caller's thread and carried by the run's [LaunchContext]; the work runs after the single-flight slot is released.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderBackendDiagnosisWiringTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val pool = Executors.newCachedThreadPool()

    private fun recorder(dump: String? = null, configure: IRecorderService.() -> Unit = {}): IRecorderService {
        val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
        return mockk(relaxed = true) {
            every { asBinder() } returns binder
            if (dump != null) every { diagnosticDump(RecorderStartupLog.DUMP_KEY, null) } returns dump
            configure()
        }
    }

    /** The launcher's answer: [launchedThisRun], and a binder from [service] when given. */
    private fun launcher(launched: Boolean, service: IRecorderService? = null, stopped: Boolean = false, spared: Boolean = false) {
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            val ctx = secondArg<LaunchContext>()
            ctx.launchedThisRun = launched
            ctx.stoppedByCall = stopped
            ctx.sparedDaemon = spared
            if (service != null) RecorderConnection.onBinderReceived(service)
            service != null
        }
    }

    private fun asNonCall(): Boolean = pool.submit<Boolean> { RecorderBackend.ensureRunning(app) }.get(10, TimeUnit.SECONDS)

    private fun asCall(): Boolean =
        pool.submit<Boolean> { BringUpDeadline.withStop({ false }) { RecorderBackend.ensureRunning(app) } }.get(10, TimeUnit.SECONDS)

    private fun timeline(): String = UsbDebuggingEvents.readForReport(app).orEmpty()

    private val goodRecord get() = RecorderStartupLog.format(
        RecorderStartupLog.Record(1L, "b", 10, RecorderStartupLog.Stage.MAIN, "java.lang.IllegalStateException", 9, listOf("server.RecorderServer.main"), "android.os.Looper.x"),
    )

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        LaunchSelfCheck.forgetForTest()
        RecorderStartupTrace.forgetForTest()
        DeathStreakLine.shared.reset()
        RecorderConnection.forceClear(TestDropReason.R)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        every { AdbShell.hasLiveConnection(any()) } returns false
        mockkObject(RecorderServerLauncher)
        // The stack names the test class (OTHER); a path whose next step does not wait on the ring read stands in for it.
        RecorderBackend.callerOverride = BringUpCaller.CALL_VAULT_APPLICATION
    }

    @After
    fun tearDown() {
        RecorderBackend.callerOverride = null
        pool.shutdownNow()
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
        BoundedCall.forgetForTest()
        LaunchSelfCheck.forgetForTest()
        RecorderStartupTrace.forgetForTest()
        DeathStreakLine.shared.reset()
    }

    @Test
    fun `a non-call launch that got no binder says one self-check line`() {
        launcher(launched = true)
        assertFalse(asNonCall())
        assertEquals(timeline(), 1, "launch self-check:".toRegex().findAll(timeline()).count())
    }

    private fun shellSaying(text: String) {
        val stream = mockk<io.github.muntashirakon.adb.AdbStream>(relaxed = true)
        val input = mockk<io.github.muntashirakon.adb.AdbInputStream>(relaxed = true)
        val source = java.io.ByteArrayInputStream(text.toByteArray())
        every { input.read(any<ByteArray>()) } answers { source.read(firstArg<ByteArray>()) }
        every { stream.openInputStream() } returns input
        every { AdbShell.openShell(any(), any()) } returns stream
    }

    private fun selfCheckLines(): Int = "launch self-check:".toRegex().findAll(timeline()).count()

    /** Lines that say the check was tried (no live connection in these tests) and lines that say a call stopped it. */
    private fun triedLines(): Int = "no live ADB connection".toRegex().findAll(timeline()).count()
    private fun skippedForCallLines(): Int = "a call is up or starting".toRegex().findAll(timeline()).count()

    @Test
    fun `a check that did not run is tried once more, then not again in this process`() {
        launcher(launched = true)
        repeat(3) { asNonCall() }
        assertEquals(timeline(), 2, selfCheckLines())
    }

    @Test
    fun `a verdict is told once per process, not at every failed launch`() {
        every { AdbShell.hasLiveConnection(any()) } returns true
        shellSaying("cv-selfcheck ok api=34\n")
        launcher(launched = true)
        repeat(3) { asNonCall() }
        assertEquals(timeline(), 1, selfCheckLines())
        assertTrue(timeline(), timeline().contains("classes load"))
    }

    @Test
    fun `a call that joined a non-call run that got no binder stops the self-check, which stays due`() {
        val inLaunch = CountDownLatch(1)
        val letLaunchEnd = CountDownLatch(1)
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            secondArg<LaunchContext>().launchedThisRun = true
            inLaunch.countDown()
            letLaunchEnd.await(10, TimeUnit.SECONDS)
            false
        }
        val leader = pool.submit<Boolean> { RecorderBackend.ensureRunning(app) }
        assertTrue(inLaunch.await(10, TimeUnit.SECONDS))
        val joiner = pool.submit<Boolean> { BringUpDeadline.withStop({ false }) { RecorderBackend.ensureRunning(app) } }
        Thread.sleep(300) // the call has joined the run in flight
        letLaunchEnd.countDown()
        joiner.get(10, TimeUnit.SECONDS)
        leader.get(10, TimeUnit.SECONDS)
        assertEquals("the check was not tried while a call joined the run: " + timeline(), 0, triedLines())
        assertEquals("and the skip is told", 1, skippedForCallLines())
        assertTrue("and it was not used up", LaunchSelfCheck.isDue(app.applicationInfo.sourceDir))
        launcher(launched = true)
        asNonCall()
        assertEquals("the next non-call failure is checked", 1, triedLines())
    }

    @Test
    fun `a call that is active stops the self-check, which stays due`() {
        mockkObject(com.baba.callvault.services.recording.CallActivity)
        every { com.baba.callvault.services.recording.CallActivity.isActive(any<android.content.Context>()) } returns true
        launcher(launched = true)
        asNonCall()
        assertEquals(timeline(), 0, triedLines())
        assertEquals(timeline(), 1, skippedForCallLines())
        assertTrue(LaunchSelfCheck.isDue(app.applicationInfo.sourceDir))
    }

    @Test
    fun `a self-check that throws is told in the always-on log, and the bring-up still returns`() {
        mockkObject(LaunchSelfCheck)
        every { LaunchSelfCheck.isDue(any()) } returns true
        every { LaunchSelfCheck.run(any(), any(), any(), any()) } throws IllegalStateException("boom")
        launcher(launched = true)
        assertFalse(asNonCall())
        assertTrue(timeline(), timeline().contains("launch self-check: not run (it threw"))
    }

    @Test
    fun `a start-up ring read that throws never turns a successful bring-up into a failure`() {
        mockkObject(RecorderStartupTrace)
        every { RecorderStartupTrace.readOnce(any(), any(), any()) } throws IllegalStateException("boom")
        launcher(launched = true, service = recorder())
        assertTrue(asNonCall())
    }

    @Test
    fun `a run the user moved to another mode meanwhile is not self-checked or read`() {
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            secondArg<LaunchContext>().launchedThisRun = true
            AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
            false
        }
        asNonCall()
        assertFalse(timeline(), timeline().contains("launch self-check:"))
    }

    @Test
    fun `a call's bring-up never runs the self-check`() {
        launcher(launched = true)
        assertFalse(asCall())
        assertFalse(timeline(), timeline().contains("launch self-check:"))
    }

    @Test
    fun `a run the call stopped, a spared daemon, or a launch that never happened is not self-checked`() {
        launcher(launched = true, stopped = true); asNonCall()
        launcher(launched = true, spared = true); asNonCall()
        launcher(launched = false); asNonCall()
        assertFalse(timeline(), timeline().contains("launch self-check:"))
    }

    @Test
    fun `a fresh binder from a non-call run reads the start-up ring once`() {
        launcher(launched = true, service = recorder(dump = goodRecord))
        assertTrue(asNonCall())
        assertTrue(timeline(), timeline().contains("recorder start-up failure earlier"))
    }

    @Test
    fun `a call's bring-up does not read the start-up ring`() {
        launcher(launched = true, service = recorder(dump = goodRecord))
        assertTrue(asCall())
        assertFalse(timeline(), timeline().contains("recorder start-up failure earlier"))
    }

    @Test
    fun `a call that joins a non-call run does not wait for the run's self-check`() {
        val inLaunch = CountDownLatch(1)
        val letLaunchEnd = CountDownLatch(1)
        val releaseCheck = CountDownLatch(1)
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            secondArg<LaunchContext>().launchedThisRun = true
            inLaunch.countDown()
            letLaunchEnd.await(10, TimeUnit.SECONDS)
            false
        }
        // The self-check blocks here until the test lets it go; a joiner that had to wait for it would never come back.
        every { AdbShell.hasLiveConnection(any()) } answers { releaseCheck.await(10, TimeUnit.SECONDS); false }
        val leader = pool.submit<Boolean> { RecorderBackend.ensureRunning(app) }
        assertTrue(inLaunch.await(10, TimeUnit.SECONDS))
        val joiner = pool.submit<Boolean> { BringUpDeadline.withStop({ false }) { RecorderBackend.ensureRunning(app) } }
        while (!RecorderBackend.standaloneRunInFlight) Thread.sleep(5)
        Thread.sleep(300) // the joiner has joined the run in flight
        letLaunchEnd.countDown()
        try {
            assertFalse("the joiner must return while the self-check is still running", joiner.get(8, TimeUnit.SECONDS))
        } finally {
            releaseCheck.countDown()
        }
        leader.get(10, TimeUnit.SECONDS)
    }

    @Test
    fun `inside a death streak the process list is taken once, outside one at every relaunch`() {
        val dumps = AtomicInteger(0)
        val svc = recorder { every { diagnosticDump("processes_times", null) } answers { dumps.incrementAndGet(); "" } }
        launcher(launched = true, service = svc)
        asNonCall(); asNonCall()
        assertEquals("outside a streak every relaunch takes it", 2, dumps.get())
        dumps.set(0)
        val now = android.os.SystemClock.elapsedRealtime()
        repeat(DeathStreakLine.STREAK_DEATHS) { i ->
            DeathStreakLine.shared.onRecorderUp(Any(), now - 1_000L * (10 - i))
            DeathStreakLine.shared.onDeath(now - 1_000L * (9 - i)) { DeathStreakLine.Facts(null, com.baba.callvault.integrations.adb.UsbDefaultMode.CHARGING, DeathStreakLine.ScreenFact.STEADY) }
        }
        launcher(launched = true, service = svc)
        asNonCall(); asNonCall()
        assertEquals("inside a streak once", 1, dumps.get())
    }

    // ---- G06-D r2 L4: the ring read never runs inline on a time-critical leader ----

    private fun dumpReads(svc: IRecorderService) = io.mockk.verify(exactly = 0) { svc.diagnosticDump(RecorderStartupLog.DUMP_KEY, null) }

    @Test
    fun `the keep-alive's VoIP arming path and the mode switch never read the ring, and say so once per recorder`() {
        for (critical in listOf(BringUpCaller.DAEMON_KEEP_ALIVE_SERVICE, BringUpCaller.SWITCH_BRING_UP)) {
            RecorderStartupTrace.forgetForTest()
            RecorderBackend.callerOverride = critical
            val svc = recorder(dump = goodRecord)
            launcher(launched = true, service = svc)
            assertTrue(asNonCall()); assertTrue(asNonCall())
            dumpReads(svc)
        }
        assertEquals(timeline(), 2, "read deferred".toRegex().findAll(timeline()).count())
        assertFalse(timeline(), timeline().contains("recorder start-up failure earlier"))
    }

    @Test
    fun `a later fresh recorder on a path that may read tells the deferred record once`() {
        RecorderBackend.callerOverride = BringUpCaller.DAEMON_KEEP_ALIVE_SERVICE
        val first = recorder(dump = goodRecord)
        launcher(launched = true, service = first)
        assertTrue(asNonCall())
        dumpReads(first)
        RecorderBackend.callerOverride = BringUpCaller.CALL_VAULT_APPLICATION
        launcher(launched = true, service = recorder(dump = goodRecord))
        assertTrue(asNonCall())
        launcher(launched = true, service = recorder(dump = goodRecord))
        assertTrue(asNonCall())
        assertEquals(timeline(), 1, "recorder start-up failure earlier".toRegex().findAll(timeline()).count())
    }

    @Test
    fun `an unknown caller is treated as time-critical`() {
        RecorderBackend.callerOverride = BringUpCaller.OTHER
        val svc = recorder(dump = goodRecord)
        launcher(launched = true, service = svc)
        assertTrue(asNonCall())
        dumpReads(svc)
    }
}
