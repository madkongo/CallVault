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
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        // #562 r4: the real call watch and trust join start threads that live for minutes (the adoption tries sleep 1 min, then 3, 10 and 30; the trust
        // join runs a whole pairing pass). They are not what these tests check, and a leftover one wakes inside a later test with that test's state.
        // The tests that need a throwing call watch or trust join stub it themselves.
        prefs.setCallWatchEnabled(false)
        mockkObject(com.baba.callvault.integrations.adb.TrustJoinWiring)
        every { com.baba.callvault.integrations.adb.TrustJoinWiring.connected(any()) } returns Unit
        mockkObject(RecorderBackend)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns true
    }

    @After fun tearDown() {
        releaseHung.countDown()
        // The real hook starts its own threads (VoIP re-arm, bounded host reads, the battery pass); none may outlive the test and write into the next one.
        val stillRunning = awaitOwnThreads()
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
        // The real hook stamps the fresh-binder time; a later test in this JVM must not read it as its own recorder's arrival.
        com.baba.callvault.services.recording.VoipStartRecovery.resetFreshBinderForTest()
        // The real hook writes always-on lines on the shared writer thread; leave its queues empty for the next test.
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.resetForTest()
        // Said last, so the clean-up above still runs for the next test.
        assertTrue("threads this test started are still running: $stillRunning", stillRunning.isEmpty())
    }

    /** A pool worker waiting for its next task (the always-on writer, the Wi-Fi join watch) lives for the process and holds no work of this test. */
    private fun isIdlePoolWorker(t: Thread): Boolean =
        (t.state == Thread.State.WAITING || t.state == Thread.State.TIMED_WAITING) &&
            t.stackTrace.any { it.className == "java.util.concurrent.ThreadPoolExecutor" && it.methodName == "getTask" }

    private fun ownBusyThreads(): List<Thread> =
        Thread.getAllStackTraces().keys.filter { it !in threadsBefore && it.name.startsWith("cv-") && it.isAlive && !isIdlePoolWorker(it) }

    /**
     * #562 r4: every thread this test started must end within [OWN_THREADS_CAP_MS]; the ones that did not are returned by name and fail the test.
     * Joining each one for 10 s (round 3) cost 10 s per long-lived thread per test, 145 s for this class, and let the threads go on into the next test.
     */
    private fun awaitOwnThreads(): List<String> {
        val deadline = System.nanoTime() + OWN_THREADS_CAP_MS * 1_000_000L
        var left = ownBusyThreads()
        while (left.isNotEmpty() && System.nanoTime() < deadline) {
            left.first().join(JOIN_SLICE_MS)
            left = ownBusyThreads()
        }
        return left.map { "${it.name} ${it.state}" }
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

    @Test fun `701 a fresh recorder is asked for what an earlier one left behind, on a thread of its own`() {
        mockkObject(com.baba.callvault.system.updates.CallInProgressGate)
        every { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(any()) } returns false
        val svc = recorder()
        var askedOn: Thread? = null
        every { svc.diagnosticDump(RecorderCrashLog.DUMP_KEY, any()) } answers { askedOn = Thread.currentThread(); "" }

        RecorderConnection.onBinderReceived(svc)

        verify(timeout = 10_000, exactly = 1) { svc.diagnosticDump(RecorderCrashLog.DUMP_KEY, any()) }
        assertTrue("$askedOn", askedOn != null && askedOn !== Thread.currentThread())
        awaitThread("cv-voip-rearm")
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

    // BabApps #562 round 3, F3: on a replay the armed state is read BEFORE the arm, and every answer (or none) still arms the recorder once.
    private val releaseHung = java.util.concurrent.CountDownLatch(1)

    /** A replay for a recorder that is the held one (so the arm is made), answering [answer] to the armed read. Returns the recorder and the late mark. */
    private fun replayHeld(onArm: () -> Unit = {}, answer: () -> String?): Pair<IRecorderService, Boolean> {
        com.baba.callvault.services.recording.VoipStartRecovery.resetFreshBinderForTest()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(60))
        val svc = recorder()
        every { svc.diagnosticDump(VoipAudioPolicy.ARMED_DUMP_KEY, null) } answers { answer() }
        every { svc.armVoipCapture() } answers { onArm(); true }
        mockkObject(RecorderConnection)
        every { RecorderConnection.service } returns svc
        val rec = RecorderConnection.ReadyRecord(svc, arrivedAt = 0L, byHandover = false).also { it.replayed = true }
        com.baba.callvault.onDaemonReady(app, rec)
        awaitThread("cv-voip-rearm")
        return svc to com.baba.callvault.services.recording.VoipStartRecovery.isLateStart(episode = 1, callDetectedAtMs = 1L)
    }

    @Test fun `a replay reads whether the recorder was armed before it arms it`() {
        val (svc, _) = replayHeld { "0" }
        io.mockk.verifyOrder {
            svc.diagnosticDump(VoipAudioPolicy.ARMED_DUMP_KEY, null)
            svc.armVoipCapture()
        }
    }

    @Test fun `a replay arms the recorder once whatever the armed read answers`() {
        listOf<() -> String?>({ "1" }, { "0" }, { null }, { throw SecurityException("not ours") }).forEachIndexed { i, answer ->
            val (svc, _) = replayHeld(answer = answer)
            try {
                verify(exactly = 1) { svc.armVoipCapture() }
            } catch (e: AssertionError) {
                throw AssertionError("answer #$i", e)
            }
            unmockkObject(RecorderConnection)
        }
    }

    @Test fun `a hung armed read is unknown, stamped, and the arm still comes within about the read's cap`() {
        var armedAt = 0L
        val started = System.nanoTime()
        val (svc, late) = replayHeld(onArm = { armedAt = System.nanoTime() }) { com.baba.callvault.awaitLikeABinder(releaseHung); "1" }
        assertTrue("unknown is stamped", late)
        verify(exactly = 1) { svc.armVoipCapture() }
        val waitedMs = (armedAt - started) / 1_000_000
        assertTrue("arm waited $waitedMs ms", armedAt != 0L && waitedMs < 1_500 + 1_000)
    }

    @Test fun `an armed read that finds the previous one still hung is unknown at once, stamped, and armed`() {
        val hung = recorder()
        every { hung.diagnosticDump(VoipAudioPolicy.ARMED_DUMP_KEY, null) } answers { com.baba.callvault.awaitLikeABinder(releaseHung); "1" }
        assertEquals(com.baba.callvault.FreshBinderStamp.Armed.UNKNOWN, com.baba.callvault.FreshBinderStamp.readArmed(hung) {})
        val started = System.nanoTime()
        val (svc, late) = replayHeld { "1" }
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("busy is unknown and stamped", late)
        verify(exactly = 1) { svc.armVoipCapture() }
        assertTrue("took $tookMs ms", tookMs < 1_500)
    }

    // F6: a replay whose policy read throws is still stamped (the throw is told by the step).
    @Test fun `a replay whose arm policy cannot be read is still stamped`() {
        mockkObject(com.baba.callvault.services.recording.LoopbackArmPolicy)
        every { com.baba.callvault.services.recording.LoopbackArmPolicy.read(any()) } throws IllegalStateException("prefs")
        val (_, late) = replayHeld { "1" }
        assertTrue(late)
    }

    // F7: a new failure kind of the same step still reaches the always-on log; a repeat of a kind does not.
    @Test fun `a step is told once per failure kind`() {
        mockkObject(com.baba.callvault.system.diagnostics.CallEndLog)
        val lines = mutableListOf<com.baba.callvault.utils.safelog.SafeLine>()
        every { com.baba.callvault.system.diagnostics.CallEndLog.record(any(), capture(lines)) } returns Unit
        val kinds = listOf(IllegalStateException("a"), IllegalArgumentException("b"), IllegalStateException("c"), IllegalArgumentException("d"))
        kinds.forEach { t -> com.baba.callvault.ReadySteps.run(app, com.baba.callvault.ReadySteps.Step.TRUST_JOIN) { throw t } }
        val told = lines.filter { it.template == com.baba.callvault.utils.safelog.templates.CallEndLines.RC_READY_STEP_FAILED }.map { it.render() }
        assertEquals(told.toString(), 2, told.size)
        assertTrue(told.toString(), told.any { it.contains("IllegalStateException") } && told.any { it.contains("IllegalArgumentException") })
    }

    private companion object {
        const val OWN_THREADS_CAP_MS = 5_000L
        const val JOIN_SLICE_MS = 50L
    }
}
