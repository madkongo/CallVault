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
 * G10-C r2 (decision 1): an on-device run of a recording that declares no length resumes at pass 3 from its checkpoint; every
 * window still reaches the labeller once; its text and boundaries equal an uninterrupted run's; a doubt walks again from the
 * front without offering the labeller a window twice. Through [SequentialResume], the walk [TranscriptionEngine] runs, and
 * real [SequentialWindows] on the ChunkPlan grid.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SequentialResumeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pass = 10_000L
    private val overlap = 1_000L
    private val lengthS = 45

    @Before fun setUp() { PassCheckpoint.root(context).deleteRecursively() }
    @After fun tearDown() { PassCheckpoint.root(context).deleteRecursively() }

    /** Windows exactly as SequentialWindows cuts a [lengthS] s call (1 kHz, scaled down), shifted by [firstOutMs]. */
    private fun windows(firstOutMs: Long = 0L): List<SequentialResume.Window> {
        val w = SequentialWindows(windowMs = pass, overlapMs = overlap, minTailMs = 4_000L)
        val sink = PcmShortSink(1024)
        val out = mutableListOf<SequentialWindows.Window>()
        repeat(lengthS) {
            val buf = java.nio.ByteBuffer.allocate(2000).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            repeat(1000) { buf.putShort(1) }
            buf.flip()
            sink.append(buf, 2000)
            while (w.ready(sink, 1000, 1)) out += w.next(sink, 1000, 1, firstOutMs)
        }
        w.finish(sink, 1000, 1, firstOutMs)?.let { out += it }
        return out.mapIndexed { i, win -> SequentialResume.Window(i, FloatArray(4), win.asChunk()) }
    }

    private class Record(val labelled: MutableList<Int> = mutableListOf(), val whispered: MutableList<Int> = mutableListOf())

    private fun run(
        session: PassCheckpoint.Session?, record: Record = Record(), stopAfter: Int? = null, firstOutMs: Long = 0L,
    ): Pair<List<TranscriptSegment>, SequentialResume> {
        var interrupted = false
        val resume = SequentialResume(session, pass, overlap)
        val out = resume.run(
            isInterrupted = { interrupted },
            walk = { labelFrom, stopWalk, onWindow ->
                for (w in windows(firstOutMs)) {
                    if (stopWalk() || interrupted) break
                    if (w.index >= labelFrom) record.labelled += w.index
                    onWindow(w)
                }
            },
            whisper = { _, chunk, i ->
                record.whispered += i
                if (i == stopAfter) interrupted = true
                listOf(TranscriptSegment(chunk.keepFromMs, chunk.keepFromMs + 500, "pass $i"))
            },
        )
        return out to resume
    }

    @Test
    fun `a sequential run resumes at pass 3, the labeller hears every window once, and the text equals an uninterrupted run's`() {
        run(PassCheckpoint.open(context, "s.ogg", "k", 1L), stopAfter = 2)

        val second = Record()
        val (segments, resume) = run(PassCheckpoint.open(context, "s.ogg", "k", 2L), second)

        assertEquals(listOf(0, 1, 2, 3, 4), second.labelled)
        assertEquals(listOf(2, 3, 4), second.whispered)
        assertEquals(2, resume.resumed)
        assertEquals(run(null).first, segments)
    }

    @Test
    fun `a window that starts elsewhere is a doubt, walked again from the front, the labeller not offered a window twice`() {
        run(PassCheckpoint.open(context, "s.ogg", "k", 1L), stopAfter = 2)

        // The decoder's first output now starts 20 ms later: every window moves.
        val second = Record()
        val (segments, resume) = run(PassCheckpoint.open(context, "s.ogg", "k", 2L), second, firstOutMs = 20L)

        assertEquals("each window offered to the labeller once", listOf(0, 1, 2, 3, 4), second.labelled)
        assertEquals("nothing stitched on a doubt: every window to whisper", listOf(0, 1, 2, 3, 4), second.whispered)
        assertEquals(0, resume.resumed)
        assertEquals(5, segments.size)
    }
}
