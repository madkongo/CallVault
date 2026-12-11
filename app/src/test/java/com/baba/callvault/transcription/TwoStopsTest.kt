/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `TwoStopsTest` (#271, H6, r2 M2), through the real Stops, the run gate, the tokens and the WorkManager
 * test driver:
 * - the recording Stop on A while B's after-call run decodes -> B continues (RED);
 * - the pill Stop during an after-call SIM wait -> not cancelled (RED);
 * - the pill Stop cancels the decoding run and the queued taps (and reaches a gate-tracked cloud run between passes, M2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TwoStopsTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        QueueTestKit.startWorkManager(workManagerRule)
        FakeNativeAbort.install()
        val prefs = AppPreferences(context)
        prefs.setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        // Charger-bound: queued requests stay queued in the test driver, as they would on a phone off the charger.
        prefs.setTranscriptionRequiresCharging(true)
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    /** [name]'s after-call request, standing in for the run that is decoding: inside the gate, with its token. */
    private fun decodingAfterCall(name: String): Pair<RunToken, java.util.UUID> {
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, name)
        val id = QueueTestKit.afterCallInfos(context, name).single().id
        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.AFTER_CALL, id))
        return RunToken(RunKind.AFTER_CALL, name, RunEngine.ON_DEVICE, workId = id).also(EngineRuns::register) to id
    }

    private fun queuedTap(name: String): java.util.UUID {
        TranscriptionScheduler.runNow(context, name, requiresCharging = true, userRequested = true)
        return QueueTestKit.tapInfos(context, name).single().id
    }

    @Test
    fun `the recording Stop on A while B's after-call run decodes leaves B running`() = runBlocking {
        val (b, bId) = decodingAfterCall("B.ogg")
        val aTap = queuedTap("A.ogg")
        val aToken = RunToken(RunKind.TAP, "A.ogg", RunEngine.ON_DEVICE, workId = aTap).also(EngineRuns::register)

        TranscriptionScheduler.stopNow(context, "A.ogg")

        assertEquals(Interrupt.UserStop, aToken.interrupt)
        assertEquals(WorkInfo.State.CANCELLED, QueueTestKit.tapInfos(context, "A.ogg").single().state)
        assertNull("B's after-call run was stopped by A's Stop (H6)", b.interrupt)
        assertEquals(WorkInfo.State.ENQUEUED, QueueTestKit.afterCallInfos(context, "B.ogg").single { it.id == bId }.state)
    }

    @Test
    fun `a recording's Stop cancels that recording's own waiting after-call run and parked run, never another's`() = runBlocking {
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "A.ogg")
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "B.ogg")
        TranscriptionParking.park(context, TranscriptionParking.Parked("A.ogg", null, false, "groq", afterCall = true))
        TranscriptionParking.park(context, TranscriptionParking.Parked("B.ogg", null, false, "groq", afterCall = true))

        TranscriptionScheduler.stopNow(context, "A.ogg")

        assertEquals("A is still queued to be transcribed after the user stopped it (r2 M1)",
            WorkInfo.State.CANCELLED, QueueTestKit.afterCallInfos(context, "A.ogg").single().state)
        assertEquals(listOf("B.ogg"), TranscriptionParking.all(context).map { it.displayName })
        assertEquals(WorkInfo.State.ENQUEUED, QueueTestKit.afterCallInfos(context, "B.ogg").single().state)
    }

    /** A request parked for mobile data that has since STARTED (which clears its record) and deferred again. */
    private fun startedParkedRun(name: String?): String {
        AppPreferences(context).setTranscriptionCloudMobileData(false)
        val parked = TranscriptionParking.Parked(name, null, userRequested = name != null, service = "groq", afterCall = false)
        TranscriptionScheduler.parkForMobileData(context, parked)
        TranscriptionParking.clear(context, parked.key)
        val unique = TranscriptionScheduler.PARKED_WORK_PREFIX + parked.key
        assertEquals(WorkInfo.State.ENQUEUED, QueueTestKit.infos(context, unique).single().state)
        return unique
    }

    @Test
    fun `a recording's Stop cancels its parked request even after that request started and lost its record`() = runBlocking {
        val unique = startedParkedRun("A.ogg")

        TranscriptionScheduler.stopNow(context, "A.ogg")

        assertEquals("the parked request outlived the recording's Stop (R2-M1)", WorkInfo.State.CANCELLED, QueueTestKit.infos(context, unique).single().state)
    }

    @Test
    fun `the pill Stop cancels a parked queue drain even after it started and lost its record`() = runBlocking {
        val unique = startedParkedRun(null)

        TranscriptionScheduler.stopNow(context)

        assertEquals("the parked queue drain outlived the pill's Stop (R2-L1)", WorkInfo.State.CANCELLED, QueueTestKit.infos(context, unique).single().state)
    }

    @Test
    fun `the pill Stop during an after-call SIM wait does not cancel that run`() = runBlocking {
        // A worker in its prelude (the SIM wait comes before the gate) holds no gate slot and no token.
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "B.ogg")

        TranscriptionScheduler.stopNow(context)

        assertEquals(WorkInfo.State.ENQUEUED, QueueTestKit.afterCallInfos(context, "B.ogg").single().state)
    }

    @Test
    fun `the pill Stop cancels the decoding run and the queued taps, cloud between passes included`() = runBlocking {
        val decodingTap = queuedTap("C.ogg")
        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.TAP, decodingTap))
        val c = RunToken(RunKind.TAP, "C.ogg", RunEngine.ON_DEVICE, workId = decodingTap).also(EngineRuns::register)
        val cloudId = queuedTap("E.ogg")
        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.TAP, cloudId))
        val cloud = RunToken(RunKind.TAP, "E.ogg", RunEngine.CLOUD, workId = cloudId).also(EngineRuns::register)
        queuedTap("D.ogg")

        TranscriptionScheduler.stopNow(context)

        assertEquals(Interrupt.UserStop, c.interrupt)
        assertEquals(Interrupt.UserStop, cloud.interrupt)
        assertEquals(WorkInfo.State.CANCELLED, QueueTestKit.tapInfos(context, "C.ogg").single().state)
        assertEquals(WorkInfo.State.CANCELLED, QueueTestKit.tapInfos(context, "D.ogg").single().state)
    }

    @Test
    fun `a pill Stop with the work list unread still stops the decoding run and cancels the taps, with a line`() = runBlocking {
        val decodingTap = queuedTap("C.ogg")
        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.TAP, decodingTap))
        val c = RunToken(RunKind.TAP, "C.ogg", RunEngine.ON_DEVICE, workId = decodingTap).also(EngineRuns::register)
        queuedTap("D.ogg")
        TranscriptionWorkList.unreadForTest = true

        TranscriptionScheduler.stopNow(context)

        assertEquals(Interrupt.UserStop, c.interrupt)
        assertEquals(WorkInfo.State.CANCELLED, QueueTestKit.tapInfos(context, "D.ogg").single().state)
        assertTrue(QueueTestKit.timeline(context).contains("transcription stop: work list unread"))
    }
}
