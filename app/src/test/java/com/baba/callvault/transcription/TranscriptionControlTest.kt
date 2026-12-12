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
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.summary.SummaryControl
import com.baba.callvault.testing.IsolatedDbRule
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

/** G10 §2.4 / §2.7 / §11 TranscriptionControlTest, InterruptRoutingTest and InterruptKindsTest (the API half). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptionControlTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cancelled = mutableListOf<String>()

    @Before
    fun setUp() {
        FakeNativeAbort.install()
        TranscriptionControl.cancelUniqueWork = { _, name -> cancelled += name }
        SummaryControl.cancelUniqueWork = { _, name -> cancelled += name }
    }

    @After
    fun tearDown() {
        EngineRuns.clearForTest()
        TranscriptionControl.cancelUniqueWork = { c, n -> androidx.work.WorkManager.getInstance(c).cancelUniqueWork(n) }
        SummaryControl.cancelUniqueWork = { c, n -> androidx.work.WorkManager.getInstance(c).cancelUniqueWork(n) }
    }

    private fun live(kind: RunKind, name: String) =
        RunToken(kind, name, if (kind == RunKind.SUMMARY) RunEngine.LLAMA else RunEngine.ON_DEVICE).also(EngineRuns::register)

    @Test
    fun `cancelFor A never touches B's decoding run or B's queued after-call work`() {
        val a = live(RunKind.TAP, "A.ogg")
        val b = live(RunKind.AFTER_CALL, "B.ogg")

        TranscriptionControl.cancelFor(context, listOf("A.ogg"), TranscriptionControl.Scope.RECORDING)

        assertTrue(a.interrupt is Interrupt.Delete)
        assertNull("another call's run was stopped (H6)", b.interrupt)
        assertTrue(TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + "A.ogg" in cancelled)
        assertTrue("cancelled another recording's work", cancelled.none { it.contains("B.ogg") })
        assertTrue("cancelled the shared tap chain", TranscriptionScheduler.MANUAL_WORK_NAME !in cancelled)
    }

    @Test
    fun `a text delete reaches the transcription and the summary of that recording, never its clip`() {
        val tap = live(RunKind.SWEEP, "A.ogg")
        val summary = live(RunKind.SUMMARY, "A.ogg")
        val clip = live(RunKind.CLIP, "A.ogg")

        TranscriptionControl.cancelFor(context, listOf("A.ogg"), TranscriptionControl.Scope.TRANSCRIPT)

        assertEquals(Interrupt.Delete(Interrupt.Delete.Scope.TEXT), tap.interrupt)
        assertEquals(Interrupt.Delete(Interrupt.Delete.Scope.TEXT), summary.interrupt)
        assertNull(clip.interrupt)
    }

    @Test
    fun `a summary-only delete reaches only that recording's summary`() {
        val tap = live(RunKind.TAP, "A.ogg")
        val summary = live(RunKind.SUMMARY, "A.ogg")
        val other = live(RunKind.SUMMARY, "B.ogg")

        SummaryControl.cancelFor(context, listOf("A.ogg"))

        assertNull(tap.interrupt)
        assertEquals(Interrupt.Delete(Interrupt.Delete.Scope.TEXT), summary.interrupt)
        assertNull(other.interrupt)
        assertEquals(listOf(SummaryControl.RUN_WORK_PREFIX + "A.ogg"), cancelled)
    }

    @Test
    fun `deleting a waiting tap's recording leaves the decoding sweep of another recording alone`() = runBlocking {
        val waitingTap = live(RunKind.TAP, "A.ogg")
        val decodingSweep = live(RunKind.SWEEP, "B.ogg")

        TranscriptCascade.deleteFor(context, listOf("A.ogg"), CascadeReason.USER_DELETE)

        assertTrue(waitingTap.interrupt is Interrupt.Delete)
        assertNull("the cascade aborted an unrelated decoding run", decodingSweep.interrupt)
    }

    @Test
    fun `deleting a recording being summarised stops the summary, not another recording's transcription`() = runBlocking {
        val summary = live(RunKind.SUMMARY, "A.ogg")
        val transcription = live(RunKind.SWEEP, "C.ogg")

        TranscriptCascade.deleteFor(context, listOf("A.ogg"), CascadeReason.USER_DELETE)

        assertEquals(Interrupt.Delete(Interrupt.Delete.Scope.RECORDING), summary.interrupt)
        assertNull(transcription.interrupt)
    }

    @Test
    fun `the in-flight view sees every live run, waiting or decoding, summaries included`() {
        live(RunKind.SUMMARY, "S.ogg")
        live(RunKind.TAP, "T.ogg")

        assertTrue(TranscriptionInFlight.isAmong(listOf("S.ogg")))
        assertTrue(TranscriptionInFlight.isAmong(listOf("x.ogg", "T.ogg")))
        assertEquals(false, TranscriptionInFlight.isAmong(listOf("x.ogg")))
    }
}
