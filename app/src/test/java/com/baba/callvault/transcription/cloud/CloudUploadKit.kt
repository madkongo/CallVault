/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.transcription.ChunkPlan
import java.io.File

/** Fakes for [CloudUploadRun]: a recording ([FakeAudio]) and a service ([FakeService]). No network, no media classes. */
internal object CloudUploadKit {

    /** What one request carried. */
    data class Request(val fileName: String, val contentType: String)

    const val OK_BODY = """{"text":"x","segments":[{"start":0.0,"end":1.0,"text":"x"}]}"""

    fun ok() = HttpReply(200, OK_BODY)

    /** A service answering each request with [reply] (0-based request number, what it carried). */
    class FakeService(private val reply: (Int, Request) -> HttpReply) : HttpPoster {
        val requests = mutableListOf<Request>()

        override fun post(url: String, headers: Map<String, String>, body: ByteArray): HttpReply {
            val text = String(body, Charsets.ISO_8859_1)
            val name = Regex("""filename="([^"]+)"""").find(text)!!.groupValues[1]
            val type = Regex("""filename="[^"]+"\r\nContent-Type: ([^\r]+)""").find(text)!!.groupValues[1]
            val request = Request(name, type)
            requests += request
            return reply(requests.size - 1, request)
        }

        val wavRequests: List<Request> get() = requests.filter { it.contentType == "audio/wav" }
    }

    /**
     * A recording of [durationMs] in [trackMime], [sizeBytes] big, named [fileName]. [declared] says whether the container
     * declares its length; [lengthMs] is what [AudioDecoder.length] would answer (0 = unknown).
     */
    class FakeAudio(
        private val dir: File,
        private val durationMs: Long,
        sizeBytes: Long,
        fileName: String = "call.ogg",
        trackMime: String = "audio/opus",
        declared: Boolean,
        lengthMs: Long = if (declared) durationMs else 0L,
        private val wavSamplesPerPass: Int = 160,
    ) : CloudAudio {
        override val probe = CloudAudioSource.Probe(fileName, sizeBytes, trackMime, channels = 1)
        override val length = AudioDecoder.Length(lengthMs, declared)

        val calls = mutableListOf<String>()

        /** Each piece [remuxSequential] made: its first packet time and the times inside it (µs). */
        val pieceTimes = mutableListOf<MutableList<Long>>()
        var pieces: List<SequentialRemux.Piece> = emptyList()

        override fun readAll(): ByteArray = ByteArray(64).also { calls += "whole" }

        override fun remuxPass(plan: List<ChunkPlan.Chunk>, index: Int, outputFormat: Int): CloudAudioSource.Cut {
            calls += "remux ${index + 1}"
            return CloudAudioSource.Cut(ByteArray(64), plan[index].decodeFromMs)
        }

        override fun decodePass(plan: List<ChunkPlan.Chunk>, index: Int, stop: () -> Boolean): Pair<Long, FloatArray> {
            calls += "decode ${index + 1}"
            return plan[index].decodeFromMs to FloatArray(wavSamplesPerPass)
        }

        override fun remuxSequential(outputFormat: Int, stop: () -> Boolean): SequentialRemux.Outcome {
            calls += "remuxSequential"
            val outcome = SequentialRemux.cut(packets(durationMs), { index -> writer(index) }, stop)
            if (outcome is SequentialRemux.Outcome.Pieces) pieces = outcome.pieces
            return outcome
        }

        override fun decodeSequential(stop: () -> Boolean, onWindow: (AudioDecoder.DecodedWindow) -> Unit) {
            calls += "decodeSequential"
            // The ChunkPlan grid, as SequentialWindows cuts it (G10-C r2): window k starts at k × PASS − overlap.
            val pass = ChunkPlan.TARGET_CHUNK_MS
            var index = 0
            while (index * pass < durationMs) {
                val start = ChunkPlan.plannedFromMs(index, CloudSeam.CLOUD_OVERLAP_MS, pass)
                val keep = index * pass
                var end = minOf((index + 1) * pass, durationMs)
                if (durationMs - end in 1 until ChunkPlan.MIN_TAIL_MS) end = durationMs
                onWindow(AudioDecoder.DecodedWindow(FloatArray(wavSamplesPerPass), ChunkPlan.Chunk(start, keep, end), index))
                if (end == durationMs) break
                index++
            }
        }

        private fun writer(index: Int): SequentialRemux.PieceWriter {
            val file = File(dir, "piece-$index.bin")
            val times = mutableListOf<Long>().also { pieceTimes += it }
            return object : SequentialRemux.PieceWriter {
                override fun write(packet: SequentialRemux.Packet, pieceTimeUs: Long) {
                    times += packet.timeUs
                    file.appendBytes(packet.bytes)
                }

                override fun finish(): File = file
                override fun abandon() {
                    file.delete()
                }
            }
        }
    }

    /** Opus-like packets, one every 20 ms, for [durationMs]. */
    fun packets(durationMs: Long, packetMs: Long = 20L): SequentialRemux.PacketSource {
        var t = 0L
        return SequentialRemux.PacketSource {
            if (t >= durationMs * 1000) null else SequentialRemux.Packet(t, byteArrayOf(1, 2, 3), 0).also { t += packetMs * 1000 }
        }
    }
}
