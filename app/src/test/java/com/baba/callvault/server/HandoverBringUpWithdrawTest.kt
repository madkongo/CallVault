/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.BoundedCall
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
 * W5 G04-D2 §2.6 (R2-H1): the call's bring-up withdraws an in-flight hand-over only once the call is ANSWERED, never while it RINGS.
 * Driven through the real [RecorderBackend.ensureRunning] and a real [SideloadHandoverRunner] whose ask is waiting for the successor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoverBringUpWithdrawTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val pool = Executors.newCachedThreadPool()
    private val nonce = "ab".repeat(16)

    /** A hand-over that has asked and now waits for its successor until it is withdrawn (or [release] opens). */
    private class WaitingDeps(val release: CountDownLatch) : SideloadHandoverRunner.Deps {
        val events = java.util.Collections.synchronizedList(mutableListOf<SideloadHandoverRunner.Event>())
        val waiting = CountDownLatch(1)
        override fun snapshot() = SideloadHandoverRunner.Snapshot(true, false, false, true, "/new/base.apk", "/old/base.apk", false, 10, 5L)
        override fun loadTries(stalePid: Int, staleStartTicks: Long) = SideloadHandoverPolicy.Tries.none(10, 5L, 1)
        override fun saveTries(t: SideloadHandoverPolicy.Tries) = Unit
        override fun phase() = CallPhase.Phase.RINGING
        override fun staleBusy(): Boolean? = false
        override fun newNonce() = "ab".repeat(16)
        override fun ask(installedApk: String, nonce: String) = SideloadHandoverRunner.Answer.Started
        override fun successorArrived() = false
        override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
            waiting.countDown()
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3_000)
            while (!cancelled() && release.count > 0 && System.nanoTime() < end) Thread.sleep(10)
            return false
        }
        override fun nowElapsed() = 1_000_000L
        override fun writeMark(stage: SideloadHandoverRunner.Stage) = Unit
        override fun log(event: SideloadHandoverRunner.Event) { events += event }
    }

    private lateinit var deps: WaitingDeps
    private lateinit var runner: SideloadHandoverRunner
    private var pass: java.util.concurrent.Future<SideloadHandoverRunner.Outcome>? = null
    private val release = CountDownLatch(1)

    private fun startHandOver() {
        deps = WaitingDeps(release)
        runner = SideloadHandoverRunner(deps)
        SideloadHandover.install(runner)
        pass = pool.submit<SideloadHandoverRunner.Outcome> { runner.runOnce() }
        assertTrue("the hand-over reached its wait", deps.waiting.await(5, TimeUnit.SECONDS))
    }

    private fun audioMode(mode: Int) { app.getSystemService(AudioManager::class.java).mode = mode }

    private fun callBringUp(): Boolean =
        pool.submit<Boolean> { BringUpDeadline.withStop({ false }) { RecorderBackend.ensureRunning(app) } }.get(10, TimeUnit.SECONDS)

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        RecorderConnection.forceClear(TestDropReason.R)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        mockkObject(RecorderServerLauncher)
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } returns true
    }

    @After
    fun tearDown() {
        release.countDown()
        runCatching { pass?.get(5, TimeUnit.SECONDS) }
        SideloadHandover.install(null)
        RespawnHandshake.shared.cancel(RespawnHandshake.Kind.HANDOVER)
        audioMode(AudioManager.MODE_NORMAL)
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
        BoundedCall.forgetForTest()
        pool.shutdownNow()
    }

    @Test
    fun `a call answered during the hand-over withdraws it, not counted and told as withdrawn by the call`() {
        startHandOver()
        assertTrue(RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
        audioMode(AudioManager.MODE_IN_CALL)

        callBringUp()

        assertEquals(SideloadHandoverRunner.Outcome.WITHDRAWN_BY_CALL, pass!!.get(5, TimeUnit.SECONDS))
        assertFalse("its nonce is withdrawn: a late successor is refused at arrival", RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
    }

    @Test
    fun `a call that is only RINGING leaves the hand-over to finish`() {
        startHandOver()
        audioMode(AudioManager.MODE_RINGTONE)

        callBringUp()

        assertTrue("still pending", RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
        assertTrue("still in flight", runner.inFlight())
    }

    @Test
    fun `an app call in communication mode is ANSWERED too`() {
        startHandOver()
        audioMode(AudioManager.MODE_IN_COMMUNICATION)

        callBringUp()

        assertEquals(SideloadHandoverRunner.Outcome.WITHDRAWN_BY_CALL, pass!!.get(5, TimeUnit.SECONDS))
    }

    @Test
    fun `no call in progress leaves it`() {
        startHandOver()
        audioMode(AudioManager.MODE_NORMAL)

        callBringUp()

        assertTrue(RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
    }

    @Test
    fun `with nothing in flight the bring-up reads no phase and withdraws nothing`() {
        SideloadHandover.install(null)
        audioMode(AudioManager.MODE_IN_CALL)
        RespawnHandshake.shared.expect(nonce, RespawnHandshake.Kind.MIC_HEAL)

        callBringUp()

        assertTrue("a mic heal's ask is never touched", RespawnHandshake.shared.isPending(RespawnHandshake.Kind.MIC_HEAL))
        RespawnHandshake.shared.cancel(RespawnHandshake.Kind.MIC_HEAL)
    }
}
