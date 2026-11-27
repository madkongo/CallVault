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
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `StopDurableLaunchTest` (§3.6, N2-105, CH04): Stop then immediate dismissal -> `releaseStaleWork`
 * completes (RED). Both transcription Stop sites launch through [TranscriptionStops.fromScreen] (a scan of the two sites, RED
 * against `scope.launch`), and that launch outlives a screen scope cancelled the moment Stop is tapped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StopDurableLaunchTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        QueueTestKit.reset(context, rows = listOf(ROW))
        QueueTestKit.startWorkManager(workManagerRule)
        runBlocking {
            TranscriptDatabase.get(context).transcriptDao().upsertTranscript(TranscriptEntry(displayName = ROW, state = TranscriptState.RUNNING))
        }
    }

    @After
    fun tearDown() = QueueTestKit.reset(context, rows = listOf(ROW))

    @Test
    fun `the pill Stop completes its release although the sheet's scope is cancelled at once`() = runBlocking {
        val screen = CoroutineScope(Job() + Dispatchers.Unconfined)
        var stop: Job? = null
        // The tap handler runs inside the screen's composition, which the closing sheet then cancels.
        screen.launch { stop = TranscriptionStops.fromScreen(context) }
        screen.cancel()

        withTimeout(TIMEOUT_MS) { stop!!.join() }

        assertNull("the stuck row was never released", runBlocking { TranscriptDatabase.get(context).transcriptDao().findTranscript(ROW) })
    }

    @Test
    fun `a recording's Stop completes its release although the page's scope is cancelled at once`() = runBlocking {
        val screen = CoroutineScope(Job() + Dispatchers.Unconfined)
        var stop: Job? = null
        screen.launch { stop = TranscriptionStops.fromScreen(context, ROW) }
        screen.cancel()

        withTimeout(TIMEOUT_MS) { stop!!.join() }

        assertNull(runBlocking { TranscriptDatabase.get(context).transcriptDao().findTranscript(ROW) })
    }

    @Test
    fun `both transcription Stop sites launch durably`() {
        val pill = source("ui/common/TranscribingPill.kt")
        val home = source("ui/screens/HomeScreen.kt")
        assertTrue("the pill's Stop is not durable", pill.contains("TranscriptionStops.fromScreen(context)"))
        assertTrue("the reading view's Stop is not durable", home.contains("onStopTranscribing = { TranscriptionStops.fromScreen(context, displayName) }"))
        listOf(pill, home).forEach { src ->
            assertTrue("a Stop still launches on a screen scope", !Regex("""\.launch \{ TranscriptionScheduler\.stopNow""").containsMatchIn(src))
        }
    }

    private fun source(path: String): String {
        val root = listOf(File("src/main/java/com/baba/callvault"), File("app/src/main/java/com/baba/callvault")).first { it.isDirectory }
        return File(root, path).readText()
    }

    private companion object {
        const val ROW = "stop-durable.ogg"
        /** A bound for a hang, not a timing assertion: the release is milliseconds of work. */
        const val TIMEOUT_MS = 30_000L
    }
}
