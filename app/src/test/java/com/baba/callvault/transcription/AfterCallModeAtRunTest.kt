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
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `AfterCallModeAtRunTest` (§3.5, N2-116): the mode switched to Manual after queueing -> no
 * transcription, with a line (RED); `apply()` cancels the waiting after-call work by its tag.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallModeAtRunTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var simAsked = 0

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        QueueTestKit.startWorkManager(workManagerRule)
        TranscriptionWorker.afterCallSimSkip = { _, _, _ -> simAsked++; false }
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    @Test
    fun `an after-call run whose mode is now Manual transcribes nothing and says why`() = runBlocking {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.MANUAL)
        val worker = TestListenableWorkerBuilder<TranscriptionWorker>(context)
            .setInputData(workDataOf(
                TranscriptionWorker.KEY_DISPLAY_NAME to "call.ogg",
                TranscriptionWorker.KEY_AFTER_CALL to true,
            )).build()

        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertEquals("the run went on to the SIM rule (and the transcription)", 0, simAsked)
        assertTrue(QueueTestKit.timeline(context).contains("after-call run dropped: mode is now manual"))
    }

    @Test
    fun `a tap is not affected by the mode`() = runBlocking {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.MANUAL)
        val worker = TestListenableWorkerBuilder<TranscriptionWorker>(context)
            .setInputData(workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to "call.ogg", TranscriptionWorker.KEY_USER_REQUESTED to true)).build()

        // No model in the test: a tap that went on is held for it (no retry, #576), it was not dropped.
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertEquals(TranscriptionParking.HoldReason.MODEL, TranscriptionParking.all(context).single().holdReason)
    }

    @Test
    fun `switching the mode away cancels the waiting after-call runs and forgets the parked ones`() = runBlocking {
        val prefs = AppPreferences(context)
        prefs.setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        prefs.setTranscriptionRequiresCharging(true)
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "B.ogg")
        TranscriptionParking.park(context, TranscriptionParking.Parked("C.ogg", null, false, "groq", afterCall = true))
        TranscriptionParking.park(context, TranscriptionParking.Parked("T.ogg", null, true, "groq", afterCall = false))

        prefs.setTranscriptionMode(TranscriptionMode.MANUAL)
        TranscriptionScheduler.apply(context)
        TranscriptionScheduler.afterCallCancel?.join()

        assertEquals(WorkInfo.State.CANCELLED, QueueTestKit.afterCallInfos(context, "B.ogg").single().state)
        assertEquals("a parked tap was forgotten too", listOf("T.ogg"), TranscriptionParking.all(context).map { it.displayName })
    }
}
