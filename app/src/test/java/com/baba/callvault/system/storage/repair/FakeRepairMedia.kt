package com.baba.callvault.system.storage.repair

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * A stand-in for MediaCodec/MediaMuxer/MediaExtractor. The decoder accepts exactly the frames the real encoder wrote ([good]) and
 * fails every other byte string, as a real AAC decoder fails on misframed data; it reports the configured format. The muxer writes a
 * plain container that [readBack] reads, so a test sees exactly which frames, pts and config the repair wrote.
 */
class FakeRepairMedia(private val good: Set<String>, var injectedDecodeErrors: Int = 0) : RepairMedia {
    var rawPlays = false
    var muxed: List<ByteArray> = emptyList()
    var muxedPts: List<Long> = emptyList()
    var decodedFrames = 0

    override fun playable(file: File): Boolean = when {
        file.name.endsWith(".ogg") || file.readBytes().let { it.size >= 4 && String(it, 0, 4) == "OggS" } -> OggRepair.verify(file) || rawPlays
        file.length() >= 4 && String(file.readBytes(), 0, 4) == "FAKE" -> true
        else -> rawPlays
    }

    override fun decodeCheck(frames: RepairMedia.Frames, count: Int, rate: Int, channels: Int, csd: ByteArray, shouldStop: () -> Boolean): RepairMedia.DecodeCheck {
        var errors = 0
        var goodFrames = 0
        for (i in 0 until count) {
            if (i % 500 == 0 && shouldStop()) return RepairMedia.DecodeCheck(errors, goodFrames, rate, channels, stopped = true)
            if (key(frames.read(i)) in good) goodFrames++ else errors++
        }
        decodedFrames += count
        val inject = minOf(injectedDecodeErrors, goodFrames)
        return RepairMedia.DecodeCheck(errors + inject, goodFrames - inject, rate, channels)
    }

    override fun mux(out: File, frames: RepairMedia.Frames, count: Int, ptsUs: (Int) -> Long, rate: Int, channels: Int, csd: ByteArray, shouldStop: () -> Boolean): Boolean {
        val list = ArrayList<ByteArray>()
        val pts = ArrayList<Long>()
        DataOutputStream(out.outputStream().buffered()).use { o ->
            o.write("FAKE".toByteArray()); o.writeInt(rate); o.writeInt(channels); o.writeInt(csd.size); o.write(csd); o.writeInt(count)
            for (i in 0 until count) {
                if (i % 500 == 0 && shouldStop()) return false
                val f = frames.read(i); list += f; pts += ptsUs(i)
                o.writeInt(f.size); o.write(f)
            }
        }
        muxed = list; muxedPts = pts
        return true
    }

    override fun readBack(file: File, wanted: IntArray): RepairMedia.ReadBack? = runCatching {
        DataInputStream(file.inputStream().buffered()).use { i ->
            val magic = ByteArray(4).also { i.readFully(it) }
            if (String(magic) != "FAKE") return null
            val rate = i.readInt(); val ch = i.readInt(); val csd = ByteArray(i.readInt()).also { i.readFully(it) }
            val n = i.readInt()
            val frames = (0 until n).map { ByteArray(i.readInt()).also { b -> i.readFully(b) } }
            RepairMedia.ReadBack(n, rate, ch, csd) { frames.getOrNull(it) }
        }
    }.getOrNull()

    companion object {
        fun key(b: ByteArray) = java.util.Base64.getEncoder().encodeToString(b)
        fun forFixture(f: RepairFixtures.Aac) = FakeRepairMedia((0 until f.frames).map { key(f.frame(it)) }.toSet())
    }
}
