/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import com.baba.callvault.summary.SummaryBlocker
import com.baba.callvault.summary.SummaryModel
import com.baba.callvault.summary.SummaryTestKit
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.HeavyModelPermit
import com.baba.callvault.transcription.RunEngine
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.transcription.RunToken
import com.baba.callvault.transcription.model.ModelRepository
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Summaries (D) `RememberSummaryStateTest` (N2-082, §6.2): the card's flow re-judges its blocker when the heavy-model
 * permit's holder changes, so "a transcription is using the cores" clears the moment it ends, with the screen left open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RememberSummaryStateTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var modelFile: File

    @Before
    fun setUp() {
        SummaryTestKit.reset(context)
        workManagerRule.start(IsolatedWorkManagerRule.synchronousConfiguration())
        // A stand-in of the right length (sparse), so the card sees the summariser as installed.
        modelFile = File(ModelRepository.modelsDir(context), SummaryModel.DEFAULT.fileName)
        RandomAccessFile(modelFile, "rw").use { it.setLength(SummaryModel.DEFAULT.sizeBytes) }
        runBlocking { SummaryTestKit.giveTranscript(context, CALL) }
    }

    @After
    fun tearDown() {
        modelFile.delete()
        SummaryTestKit.reset(context)
    }

    @Test
    fun `the permit holder clears and the card re-judges`() = runBlocking {
        val transcription = RunToken(RunKind.SWEEP, "other.ogg", RunEngine.ON_DEVICE)
        check(HeavyModelPermit.tryAcquire(transcription))
        val states = Channel<SummaryCardState>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.IO) {
            summaryCardStates(context, WorkManager.getInstance(context), CALL).collect { states.send(it) }
        }
        try {
            withTimeout(FIRST_MS) {
                while (states.receive() != SummaryCardState.Blocked(SummaryBlocker.TRANSCRIBING)) Unit
            }
            HeavyModelPermit.release(transcription)
            val next = withTimeout(REACT_MS) {
                var s = states.receive()
                while (s == SummaryCardState.Blocked(SummaryBlocker.TRANSCRIBING)) s = states.receive()
                s
            }
            assertEquals(SummaryCardState.Offered, next)
        } finally {
            if (HeavyModelPermit.isHeldBy(transcription)) HeavyModelPermit.release(transcription)
            collector.cancel()
        }
    }

    private companion object {
        const val CALL = "call.ogg"
        const val FIRST_MS = 30_000L
        const val REACT_MS = 5_000L
    }
}
