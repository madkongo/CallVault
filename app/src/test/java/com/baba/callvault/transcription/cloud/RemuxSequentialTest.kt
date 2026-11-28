/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.transcription.ChunkPlan
import com.baba.callvault.transcription.cloud.CloudUploadKit.FakeAudio
import com.baba.callvault.transcription.cloud.CloudUploadKit.FakeService
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 "Cloud (E)": `RemuxSequentialTest`: an unknown-length Opus file → container pieces, with the overlap replayed
 * and no WAV (RED).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemuxSequentialTest {

    @get:Rule val tmp = TemporaryFolder()

    private val prefs = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("test_remux_sequential", Context.MODE_PRIVATE)
    private val groq = CloudEndpoint.resolve(TranscriptionService.GROQ, null, null)!!

    @After
    fun reset() {
        prefs.edit().clear().commit()
        WavProbeVerdicts.resetForTest()
        DebugFaults.readForTest = null
    }

    private val passUs = ChunkPlan.TARGET_CHUNK_MS * 1000
    private val overlapUs = CloudSeam.CLOUD_OVERLAP_MS * 1000

    @Test
    fun `an unknown-length Opus file is cut into container pieces with the run-up replayed, and no WAV is sent`() {
        // 2 MB of Opus whose container declares no length: 12 min of sample time.
        val audio = FakeAudio(tmp.newFolder(), durationMs = 12 * 60_000L, sizeBytes = 2_000_000L, declared = false)
        val service = FakeService { _, _ -> CloudUploadKit.ok() }
        val alwaysOn = mutableListOf<String>()
        CloudUploadRun(
            groq, CloudTranscriptionClient(service), "k", null, audio, ContainerRefusals(prefs), { false }, { }, { alwaysOn += it.render() },
        ).run()

        assertEquals(listOf("remuxSequential"), audio.calls)
        assertEquals(List(3) { CloudUploadKit.Request("chunk.ogg", "audio/ogg") }, service.requests)
        assertEquals(emptyList<CloudUploadKit.Request>(), service.wavRequests)

        // Piece 2 starts at the packet at or before 4:30 (plannedFromMs(1)) and replays 4:30-5:00 at its head.
        val pieces = audio.pieces
        assertEquals(listOf(0L, 270_000L, 570_000L), pieces.map { it.plannedFromMs })
        assertEquals(listOf(0L, 270_000L, 570_000L), pieces.map { it.actualFromMs })
        assertEquals(listOf(0L, 300_000L, 600_000L), pieces.map { it.keepFromMs })
        val second = audio.pieceTimes[1]
        assertEquals(passUs - overlapUs, second.first())
        assertTrue("the run-up was not replayed", second.count { it < passUs } == (overlapUs / 20_000).toInt())
        assertEquals(passUs, second.first { it >= passUs })
        // Every packet is in one piece's own part exactly once (the run-ups aside): nothing dropped, nothing doubled.
        val own = audio.pieceTimes.flatMapIndexed { i, times -> times.filter { it >= i * passUs } }
        assertEquals((0L until 12 * 60_000L * 1000 step 20_000).toList(), own)
        // The pieces are deleted once sent.
        assertTrue(pieces.none { it.file.exists() })
        assertTrue(alwaysOn.any { it.startsWith("cloud passes: passes=3 seams=") })
    }

    @Test
    fun `each piece starts at the planned time or one packet before it, never later`() {
        // 70 ms packets do not land on the planned 270 000 ms: the run-up starts at the packet before it.
        val written = mutableListOf<MutableList<Long>>()
        val outcome = SequentialRemux.cut(CloudUploadKit.packets(11 * 60_000L, packetMs = 70L), { index ->
            val times = mutableListOf<Long>().also { written += it }
            object : SequentialRemux.PieceWriter {
                override fun write(packet: SequentialRemux.Packet, pieceTimeUs: Long) {
                    if (times.isEmpty()) assertEquals(0L, pieceTimeUs) // times start at zero in each piece
                    times += packet.timeUs
                }
                override fun finish() = File(tmp.root, "p$index")
                override fun abandon() = Unit
            }
        }, { false }) as SequentialRemux.Outcome.Pieces
        outcome.pieces.drop(1).forEach { piece ->
            assertTrue("${piece.actualFromMs} after ${piece.plannedFromMs}", piece.actualFromMs <= piece.plannedFromMs)
            assertTrue("${piece.actualFromMs} too early", piece.plannedFromMs - piece.actualFromMs < 70)
        }
        assertEquals(ChunkPlan.plannedFromMs(2, CloudSeam.CLOUD_OVERLAP_MS), outcome.pieces[2].plannedFromMs)
    }

    @Test
    fun `a failing piece refuses the whole result and leaves no file behind`() {
        val dir = tmp.newFolder()
        val outcome = SequentialRemux.cut(CloudUploadKit.packets(12 * 60_000L), { index ->
            val file = File(dir, "p$index").apply { writeText("x") }
            object : SequentialRemux.PieceWriter {
                override fun write(packet: SequentialRemux.Packet, pieceTimeUs: Long) {
                    if (index == 1 && packet.timeUs > passUs + 60_000_000) throw IllegalStateException("muxer")
                }
                override fun finish() = file
                override fun abandon() {
                    file.delete()
                }
            }
        }, { false })
        assertEquals("IllegalStateException", (outcome as SequentialRemux.Outcome.Refused).reason.render())
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun `a stop while cutting gives Stopped and no piece`() {
        var reads = 0
        val dir = tmp.newFolder()
        val outcome = SequentialRemux.cut(CloudUploadKit.packets(12 * 60_000L), { index ->
            val file = File(dir, "p$index").apply { writeText("x") }
            object : SequentialRemux.PieceWriter {
                override fun write(packet: SequentialRemux.Packet, pieceTimeUs: Long) = Unit
                override fun finish() = file
                override fun abandon() {
                    file.delete()
                }
            }
        }, { ++reads > 20_000 })
        assertEquals(SequentialRemux.Outcome.Stopped, outcome)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun `the shared plan rule is 0, then k times five minutes less the overlap`() {
        assertEquals(0L, ChunkPlan.plannedFromMs(0, 30_000L))
        assertEquals(270_000L, ChunkPlan.plannedFromMs(1, 30_000L))
        assertEquals(870_000L, ChunkPlan.plannedFromMs(3, 30_000L))
        assertEquals(0L, ChunkPlan.plannedFromMs(1, 400_000L))
    }

    @Test
    fun `a write failure in a new piece's run-up releases that piece and leaves no file`() {
        val dir = tmp.newFolder()
        val abandoned = mutableListOf<Int>()
        val outcome = SequentialRemux.cut(CloudUploadKit.packets(12 * 60_000L), { index ->
            val file = File(dir, "p$index").apply { writeText("x") }
            object : SequentialRemux.PieceWriter {
                override fun write(packet: SequentialRemux.Packet, pieceTimeUs: Long) {
                    if (index == 1) throw IllegalStateException("disk full") // the first run-up write of piece 2
                }
                override fun finish() = file
                override fun abandon() {
                    abandoned += index
                    file.delete()
                }
            }
        }, { false })
        assertEquals("IllegalStateException", (outcome as SequentialRemux.Outcome.Refused).reason.render())
        assertEquals(listOf(1), abandoned)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }
}
