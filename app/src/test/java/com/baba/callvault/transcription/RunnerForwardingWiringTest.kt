/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `RunnerForwardingWiringTest` (§3.2, L6): a run queued under a name the recording no longer has runs
 * under the name it has NOW. The token (the claim), the store and the decode all use the resolved name. Through the real
 * runner, catalog and transcript database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RunnerForwardingWiringTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = runBlocking {
        QueueTestKit.reset(context, rows = listOf(OLD, NEW), catalogued = listOf(OLD, NEW))
        RecordingCatalog.recordLocal(context, NEW, "content://local/$NEW".toUri(), 10L, 100L, origin = RecordingOrigin.RECORDED)
    }

    @After
    fun tearDown() = QueueTestKit.reset(context, rows = listOf(OLD, NEW), catalogued = listOf(OLD, NEW))

    @Test
    fun `a run queued before the rename claims, decodes and stores under the new name`() = runBlocking {
        RenameForwarding.commit(context, OLD, NEW)
        val decoded = mutableListOf<String>()
        val runner = TranscriptionRunner(context) { _, uri, _, _, _, _, _ ->
            decoded += uri.toString()
            listOf(TranscriptSegment(0, 1000, "hello"))
        }
        val tokens = mutableListOf<RunToken>()
        runner.onToken = { tokens += it }

        val stored = runner.runOne("small-q5_1", "/models/small.bin", "en", OLD, request = RunRequest(RunKind.TAP))

        assertTrue("the renamed recording was not transcribed", stored)
        assertEquals(NEW, tokens.single().name)
        assertEquals(listOf("content://local/$NEW"), decoded)
        val dao = TranscriptDatabase.get(context).transcriptDao()
        assertEquals(TranscriptState.DONE, dao.findTranscript(NEW)?.state)
        assertNull("a row was created under the old name", dao.findTranscript(OLD))
    }

    @Test
    fun `an unreadable catalog leaves the run waiting, not consumed`() = runBlocking {
        RenameForwarding.catalogContains = { _, _ -> null }
        val runner = TranscriptionRunner(context) { _, _, _, _, _, _, _ -> error("must not decode") }

        assertFalse(runner.runOne("small-q5_1", "/models/small.bin", "en", OLD, request = RunRequest(RunKind.TAP)))

        assertTrue("an unread catalog was not a resumable stop", runner.systemStopped)
    }

    private companion object {
        const val OLD = "20261120_101500_in_old.ogg"
        const val NEW = "20261120_101500_in_new.ogg"
    }
}
