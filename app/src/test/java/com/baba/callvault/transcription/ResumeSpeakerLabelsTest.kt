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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 C `ResumeSpeakerLabelsTest`: a resumed run feeds the labeller every pass (the skipped ones are decoded, not sent to
 * whisper), so its turns match an uninterrupted run; and its text equals the uninterrupted run's (the E4 merge gate, on the
 * JVM). Through [PassResume], the walk [TranscriptionEngine] runs, and a real checkpoint file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ResumeSpeakerLabelsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val plan = ChunkPlan.plan(20 * 60_000L)

    @Before fun setUp() { PassCheckpoint.root(context).deleteRecursively() }
    @After fun tearDown() { PassCheckpoint.root(context).deleteRecursively() }

    private class Walk(val labelled: MutableList<Int> = mutableListOf(), val whispered: MutableList<Int> = mutableListOf())

    private fun walk(session: PassCheckpoint.Session?, stopAfterWhisperOf: Int? = null, record: Walk = Walk()): Pair<List<TranscriptSegment>, PassResume> {
        var interrupted = false
        val resume = PassResume(session, plan)
        val out = resume.run(
            isInterrupted = { interrupted },
            decode = { i, feed -> if (feed) record.labelled += i; PassResume.Slice(plan[i].decodeFromMs, FloatArray(8)) },
            whisper = { _, chunk, i ->
                record.whispered += i
                if (i == stopAfterWhisperOf) interrupted = true // a yield lands during this pass: its result is partial
                listOf(TranscriptSegment(chunk.keepFromMs, chunk.keepFromMs + 500, "pass $i"))
            },
        )
        return out to resume
    }

    @Test
    fun `a resumed run decodes every pass for the labeller and sends only the unfinished ones to whisper`() {
        // First run: passes 1 and 2 finish, a yield lands in pass 3 (not written).
        walk(PassCheckpoint.open(context, "a.ogg", "k", 1L), stopAfterWhisperOf = 2)

        val second = Walk()
        val (segments, resume) = walk(PassCheckpoint.open(context, "a.ogg", "k", 2L), record = second)

        assertEquals("the labeller hears the whole call", listOf(0, 1, 2, 3), second.labelled)
        assertEquals("whisper only for the passes not kept", listOf(2, 3), second.whispered)
        assertEquals(2, resume.resumed)
        val (uninterrupted, _) = walk(null)
        assertEquals("the resumed text equals an uninterrupted run's", uninterrupted, segments)
    }
}
