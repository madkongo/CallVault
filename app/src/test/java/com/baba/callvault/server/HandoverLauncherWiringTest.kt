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
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
 * W5 G04-D2 §2.6, through the REAL launcher (`ensureServerRunningLocked`) and a REAL [SideloadHandoverRunner]: the launcher waits for an
 * in-flight hand-over, withdraws it only once it holds a live shell and right before its launch, and that withdraw is not a failed try.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoverLauncherWiringTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val pool = Executors.newCachedThreadPool()
    private val nonce = "ab".repeat(16)

    /** A hand-over that has asked and waits for its successor until it is cancelled (or [releaseMs] pass). */
    private class Waiting(val releaseMs: Long = 40_000L) : SideloadHandoverRunner.Deps {
        val waiting = CountDownLatch(1)
        val saved = mutableListOf<SideloadHandoverPolicy.Tries>()
        val events = java.util.Collections.synchronizedList(mutableListOf<SideloadHandoverRunner.Event>())
        override fun snapshot() = SideloadHandoverRunner.Snapshot(true, false, false, true, "/new/base.apk", "/old/base.apk", false, 10, 5L)
        override fun loadTries(stalePid: Int, staleStartTicks: Long) = SideloadHandoverPolicy.Tries.none(10, 5L, 1)
        override fun saveTries(t: SideloadHandoverPolicy.Tries) { saved += t }
        override fun phase() = CallPhase.Phase.RINGING
        override fun staleBusy(): Boolean? = false
        override fun newNonce() = "ab".repeat(16)
        override fun ask(installedApk: String, nonce: String) = SideloadHandoverRunner.Answer.Started
        override fun successorArrived() = false
        override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
            waiting.countDown()
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(releaseMs)
            while (!cancelled() && System.nanoTime() < end) Thread.sleep(10)
            return false
        }
        override fun nowElapsed() = 1_000_000L
        override fun writeMark(stage: SideloadHandoverRunner.Stage) = Unit
        override fun log(event: SideloadHandoverRunner.Event) { events += event }
    }

    private var pass: java.util.concurrent.Future<SideloadHandoverRunner.Outcome>? = null

    private fun startHandOver(deps: Waiting): SideloadHandoverRunner {
        val r = SideloadHandoverRunner(deps)
        SideloadHandover.install(r)
        pass = pool.submit<SideloadHandoverRunner.Outcome> { r.runOnce() }
        assertTrue("the hand-over reached its wait", deps.waiting.await(5, TimeUnit.SECONDS))
        return r
    }

    @Before
    fun setUp() {
        RecorderConnection.forceClear(TestDropReason.R)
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
        SideloadHandover.install(null)
        SideloadHandover.launcherDone()
        RespawnHandshake.shared.cancel(RespawnHandshake.Kind.HANDOVER)
        runCatching { pass?.cancel(true) }
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
        pool.shutdownNow()
    }

    private fun locked(launch: LaunchContext, timeoutMs: Long = 3_000L): Boolean {
        val m = RecorderServerLauncher::class.java.getDeclaredMethod(
            "ensureServerRunningLocked", Context::class.java, LaunchContext::class.java, Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return m.invoke(RecorderServerLauncher, app, launch, timeoutMs) as Boolean
    }

    @Test
    fun `the launcher waits for an in-flight hand-over and takes its recorder when it arrives, launching nothing`() {
        val deps = Waiting()
        startHandOver(deps)
        val service = mockk<IRecorderService>(relaxed = true) { every { asBinder() } returns mockk(relaxed = true) { every { isBinderAlive } returns true } }
        pool.submit { Thread.sleep(500); RecorderConnection.onBinderReceived(service) }
        val launch = LaunchContext(BringUpCaller.OTHER)

        val up = locked(launch)

        assertTrue("the hand-over's recorder is the one host", up)
        assertFalse("nothing was launched", launch.launchedThisRun)
        verify(exactly = 0) { AdbShell.ensureConnected(any()) }
        assertTrue("the hand-over was not cancelled by the wait", RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
        assertTrue(
            "r2 M7: the wait is told in the always-on setup log, with how long and how it ended",
            org.robolectric.shadows.ShadowLog.getLogs().any { it.msg.contains("ms for a sideload hand-over in flight before launching: ") && it.msg.contains("CONNECTED") },
        )
    }

    @Test
    fun `a hand-over still in flight when the launcher holds a live shell is withdrawn right before the launch, and not counted`() {
        val deps = Waiting()
        val runner = startHandOver(deps)
        val pendingAtConnect = AtomicReference<Boolean?>()
        val inFlightAtConnect = AtomicReference<Boolean?>()
        val pendingAtLaunch = AtomicReference<Boolean?>()
        val liveAtLaunch = AtomicReference<Boolean?>()
        every { AdbShell.ensureConnected(any()) } answers {
            // Only the FIRST connect of the run: a later attempt happens after the launch and the withdraw.
            pendingAtConnect.compareAndSet(null, RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
            inFlightAtConnect.compareAndSet(null, runner.inFlight())
            true
        }
        every { AdbShell.openExec(any(), any()) } answers {
            pendingAtLaunch.compareAndSet(null, RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
            liveAtLaunch.compareAndSet(null, SideloadHandover.launcherLive)
            throw IllegalStateException("no shell in this test")
        }
        val launch = LaunchContext(BringUpCaller.OTHER)
        // Robolectric's SystemClock does not follow real sleeps: move it past the wait's budget while the launcher polls (the hand-over stays in flight).
        pool.submit { Thread.sleep(400); org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(HandoverWait.BUDGET_MS + 1_000L)) }

        locked(launch)

        assertEquals("the launcher waited, never cancelled, before it connected", true, pendingAtConnect.get())
        assertEquals(true, inFlightAtConnect.get())
        assertEquals("withdrawn only once the shell was live, before the launch ran", false, pendingAtLaunch.get())
        assertEquals("the runner skips LAUNCHER_LIVE while the launcher holds the shell", true, liveAtLaunch.get())
        assertEquals(SideloadHandoverRunner.Outcome.WITHDRAWN_BY_LAUNCHER, pass!!.get(5, TimeUnit.SECONDS))
        assertTrue("a withdraw is a system act: no try was counted (the spawn itself is saved, r2b)", deps.saved.all { it.count == 0 })
        assertFalse(SideloadHandover.launcherLive)
    }

    @Test
    fun `a launcher that never reaches a live shell leaves the hand-over alone (off Wi-Fi, no loopback)`() {
        RespawnHandshake.shared.expect(nonce, RespawnHandshake.Kind.HANDOVER)
        SideloadHandover.install(SideloadHandoverRunner(Waiting()))
        every { AdbShell.ensureConnected(any()) } returns false
        every { AdbShell.forceReconnect(any()) } returns false
        val launch = LaunchContext(BringUpCaller.OTHER)

        assertFalse(locked(launch))

        assertTrue("never withdrawn: the shell was never proven", RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
        assertFalse(SideloadHandover.launcherLive)
    }
}
