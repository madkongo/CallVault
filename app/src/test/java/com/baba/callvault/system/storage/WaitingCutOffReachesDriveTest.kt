/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.SafeLine
import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * N2-028 / #193 (G16 §2.1): a waiting cut-off reaches route, transcription, the details-file route, the waveform and the health
 * record once each, the route last, and is never asked about. Replaces the pinned WaitingPublisherTest case that kept it off Drive.
 * Runs the real [WaitingPublisher] into the real [SavedCallSteps], with only the phone steps faked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WaitingCutOffReachesDriveTest {

    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_800_000_000_000L

    @Before fun setUp() { LiveStagingFiles.clearForTest(); com.baba.callvault.services.recording.PlayableFile.checkForTest = { true } }
    @After fun tearDown() { LiveStagingFiles.clearForTest(); com.baba.callvault.services.recording.PlayableFile.checkForTest = null }

    private class Env(override val files: List<File>, override val now: Long, val steps: SavedCallStepsTableTest.RecordingSteps) : WaitingPublisher.Env {
        val healthStarts = ArrayList<Long?>()
        override fun folderProblem(): String? = null
        override fun callActive() = false
        override fun publish(file: File, name: String, mimeType: String): Pair<Uri, String> = "content://x/document/$name".toUri() to name
        override suspend fun beforeCatalog(name: String, uri: Uri, mimeType: String, note: WaitingNote) = false
        override suspend fun catalog(name: String, uri: Uri, bytes: Long, startedAt: Long): Throwable? = null
        override suspend fun afterSaved(saved: SavedCallSteps.Saved) {
            healthStarts += saved.startedAt
            SavedCallSteps.afterSaved(saved, steps)
        }
        override fun record(line: SafeLine) {}
    }

    private fun cutOff(extra: Map<String, String> = emptyMap()): File {
        val f = File(tmp.root, "rec_wait_1.tmp").apply { writeBytes(ByteArray(500)); setLastModified(now - CutOffRescuePolicy.QUIET_MS - 1) }
        WaitingNote.write(f, WaitingNote(StagingNote("none", "c.ogg", "audio/ogg", now - 60_000L, extra = extra), null), durable = true)
        return f
    }

    @Test
    fun `a waiting cut-off gets every step once, the route last, and no question`() = runBlocking {
        val steps = SavedCallStepsTableTest.RecordingSteps()
        assertEquals(1, WaitingPublisher.run(Env(listOf(cutOff()), now, steps)).saved)
        assertEquals(listOf("sidecar", "transcribe", "waveform", "length", "health", "route"), steps.calls)
        assertEquals("route", steps.calls.last())
        assertFalse(steps.calls.contains("ask"))
    }

    @Test
    fun `a recovered note's mtime start is never passed as a recording start`() = runBlocking {
        val steps = SavedCallStepsTableTest.RecordingSteps()
        val env = Env(listOf(cutOff(mapOf(WaitingRecovery.KEY_STARTED_FROM to WaitingRecovery.STARTED_FROM_MTIME))), now, steps)
        WaitingPublisher.run(env)
        assertNull(env.healthStarts.single())
    }
}
