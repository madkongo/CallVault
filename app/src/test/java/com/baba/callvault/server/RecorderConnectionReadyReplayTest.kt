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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    // ---- the replay itself: once per delivery, the held one only -------------------------------------------------

    private fun deliverBeforeHook(svc: IRecorderService) = RecorderConnection.onBinderReceived(svc)

    private fun install(seen: MutableList<RecorderConnection.ReadyRecord>, posted: MutableList<() -> Unit>) =
        RecorderConnection.installDaemonReadyHook(app, { seen += it }, { posted += it })

    @Test fun `a recorder delivered after the hook runs its work at once, and the install had nothing to replay`() {
        val seen = mutableListOf<RecorderConnection.ReadyRecord>()
        val posted = mutableListOf<() -> Unit>()
        install(seen, posted)
        val svc = recorder()

        RecorderConnection.onBinderReceived(svc)

        assertEquals(1, seen.size)
        assertTrue(seen.single().service === svc)
        assertFalse("a live delivery is not a replay", seen.single().replayed)
        assertTrue(posted.isEmpty())
    }

    @Test fun `the same delivery runs its work once however often its replay is run`() {
        val svc = recorder()
        deliverBeforeHook(svc)
        val seen = mutableListOf<RecorderConnection.ReadyRecord>()
        val posted = mutableListOf<() -> Unit>()

        install(seen, posted)
        assertEquals("nothing runs until the replay is posted", 0, seen.size)
        posted.single().invoke()
        posted.single().invoke()

        assertEquals(1, seen.size)
        assertTrue(seen.single().replayed)
    }

    @Test fun `of two recorders delivered before the hook only the newer one is replayed`() {
        val older = recorder()
        val newer = recorder()
        deliverBeforeHook(older)
        deliverBeforeHook(newer)
        val seen = mutableListOf<RecorderConnection.ReadyRecord>()
        val posted = mutableListOf<() -> Unit>()

        install(seen, posted)
        posted.forEach { it() }

        assertEquals(1, seen.size)
        assertTrue(seen.single().service === newer)
    }

    @Test fun `a replay posted for one recorder is skipped when a newer one has been delivered since, and the newer one runs live`() {
        val older = recorder()
        val newer = recorder()
        deliverBeforeHook(older)
        val seen = mutableListOf<RecorderConnection.ReadyRecord>()
        val posted = mutableListOf<() -> Unit>()
        install(seen, posted)

        RecorderConnection.onBinderReceived(newer) // delivered live, before the older one's replay got its turn
        posted.forEach { it() }

        assertEquals("only the held recorder's work ran", 1, seen.size)
        assertTrue(seen.single().service === newer)
    }

    @Test fun `a recorder that died before its replay is not replayed`() {
        val svc = recorder()
        deliverBeforeHook(svc)
        val binder = svc.asBinder()
        every { binder.isBinderAlive } returns false
        RecorderConnection.onBinderDied()
        val seen = mutableListOf<RecorderConnection.ReadyRecord>()
        val posted = mutableListOf<() -> Unit>()

        install(seen, posted)
        posted.forEach { it() }

        assertEquals(0, seen.size)
    }

    @Test fun `a hand-over delivery before the hook keeps its hand-over flag and its arrival time for the replay`() {
        val svc = recorder()
        SideloadHandover.armingByHandover(true) { RecorderConnection.onBinderReceived(svc) }
        val seen = mutableListOf<RecorderConnection.ReadyRecord>()
        val posted = mutableListOf<() -> Unit>()

        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(5))
        install(seen, posted)
        posted.forEach { it() }

        val rec = seen.single()
        assertTrue(rec.byHandover)
        assertTrue("arrived five seconds before the replay ran", android.os.SystemClock.elapsedRealtime() - rec.arrivedAt >= 5_000)
        // A later ordinary delivery is not by hand-over.
        RecorderConnection.onBinderReceived(recorder())
        assertFalse(seen.last().byHandover)
    }

    @Test fun `a failing hook is told once and its delivery is not retried`() {
        val svc = recorder()
        deliverBeforeHook(svc)
        var runs = 0
        val posted = mutableListOf<() -> Unit>()
        RecorderConnection.installDaemonReadyHook(app, { runs++; error("boom") }, { posted += it })

        posted.single().invoke()
        posted.single().invoke()

        assertEquals(1, runs)
    }

    @Test fun `the replay stamps the fresh-binder time with the replay time, not the arrival time`() {
        mockkObject(com.baba.callvault.services.recording.VoipStartRecovery)
        val stamps = mutableListOf<Long>()
        every { com.baba.callvault.services.recording.VoipStartRecovery.noteFreshBinder(capture(stamps)) } just runs
        val svc = recorder()
        RecorderConnection.onBinderReceived(svc)
        val arrived = android.os.SystemClock.elapsedRealtime()
        val posted = mutableListOf<() -> Unit>()

        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(7))
        wireRecorderReady(app) { posted += it }
        posted.forEach { it() }
        awaitThread("cv-voip-rearm")

        assertEquals(1, stamps.size)
        assertTrue("the recorder is armed at replay time, so a call seen before that is judged against the replay", stamps.single() >= arrived + 7_000)
    }

    // L2: the replay, a skipped one and a failing one are said in the always-on log (CallEndLog), which survives after the setup journal has stopped.
    private fun toldTemplates(block: () -> Unit): List<com.baba.callvault.utils.safelog.templates.LogTemplate> {
        RecorderConnection.onDaemonReady = null // each case starts before the application's hook, with nothing parked
        RecorderConnection.resetReadyForTest()
        mockkObject(com.baba.callvault.system.diagnostics.CallEndLog)
        val lines = mutableListOf<com.baba.callvault.utils.safelog.SafeLine>()
        every { com.baba.callvault.system.diagnostics.CallEndLog.record(any(), capture(lines)) } just runs
        block()
        return lines.map { it.template }
    }

    @Test fun `a replay, a skipped replay and a failing hook are each said in the always-on log`() {
        val replayed = toldTemplates {
            deliverBeforeHook(recorder())
            val posted = mutableListOf<() -> Unit>()
            RecorderConnection.installDaemonReadyHook(app, { }, { posted += it })
            posted.forEach { it() }
        }
        assertTrue(replayed.toString(), com.baba.callvault.utils.safelog.templates.CallEndLines.RC_READY_REPLAYED in replayed)

        val skipped = toldTemplates {
            val older = recorder()
            deliverBeforeHook(older)
            val posted = mutableListOf<() -> Unit>()
            RecorderConnection.installDaemonReadyHook(app, { }, { posted += it })
            RecorderConnection.onBinderReceived(recorder())
            posted.forEach { it() }
        }
        assertTrue(skipped.toString(), com.baba.callvault.utils.safelog.templates.CallEndLines.RC_READY_STALE in skipped)

        val failed = toldTemplates {
            RecorderConnection.installDaemonReadyHook(app, { error("boom") }, { })
            RecorderConnection.onBinderReceived(recorder())
        }
        assertTrue(failed.toString(), com.baba.callvault.utils.safelog.templates.CallEndLines.RC_DAEMON_READY_FAILED in failed)
    }

    // BabApps #562 round 2: nothing a hook throws may stop the delivery (onConnected here; the provider's death link comes after the arm returns).
    private fun deliveryAfterHookThrows(t: Throwable): Pair<SuccessorArrival.Verdict, Int> {
        var connected = 0
        RecorderConnection.onConnected = { connected++ }
        RecorderConnection.onDaemonReady = { throw t }
        val svc = recorder()
        val verdict = SuccessorArrival.handle(
            nonce = null, consume = { true }, busyReason = { null }, killOthers = {}, arm = { RecorderConnection.onBinderReceived(svc) }, refuse = {},
        )
        return verdict to connected
    }

    @Test fun `a hook cancelled by a bounded call does not stop the delivery`() {
        val (verdict, connected) = deliveryAfterHookThrows(kotlinx.coroutines.CancellationException("the bounded call was cancelled"))
        assertEquals(SuccessorArrival.Verdict.ORDINARY, verdict)
        assertEquals(1, connected)
    }

    @Test fun `a hook that fails with an Error does not stop the delivery`() {
        val (verdict, connected) = deliveryAfterHookThrows(NoSuchMethodError("a recorder newer than this app"))
        assertEquals(SuccessorArrival.Verdict.ORDINARY, verdict)
        assertEquals(1, connected)
    }
}
