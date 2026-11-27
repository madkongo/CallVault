package com.baba.callvault.system.storage.repair

import java.io.ByteArrayOutputStream

/**
 * Real encoder output for the repair tests (G02-E), built by tools/repair-fixtures/make-fixtures.sh: ffmpeg's AAC encoder (`_ff`) and
 * Apple's AudioToolbox encoder (`_at`), two different encoders. ADTS framing gives each access unit's true length, which is what
 * MediaMuxer's mdat no longer says.
 */
object RepairFixtures {

    fun bytes(name: String): ByteArray =
        requireNotNull(RepairFixtures::class.java.classLoader!!.getResourceAsStream("repair/$name")) { "missing fixture $name" }.use { it.readBytes() }

    class Aac(val payload: ByteArray, val sizes: IntArray, val rate: Int, val channels: Int, val csd: ByteArray) {
        val frames: Int get() = sizes.size
        fun offsets(): LongArray { val o = LongArray(sizes.size); var at = 0L; sizes.forEachIndexed { i, s -> o[i] = at; at += s }; return o }
        fun frame(i: Int): ByteArray { val o = offsets()[i].toInt(); return payload.copyOfRange(o, o + sizes[i]) }
        /** The same frames [times] over: a longer stream of the same real frames (10 s fixtures are too short to decide 48 kHz). */
        fun repeat(times: Int): Aac {
            val p = ByteArray(payload.size * times)
            repeat(times) { System.arraycopy(payload, 0, p, it * payload.size, payload.size) }
            return Aac(p, IntArray(sizes.size * times) { sizes[it % sizes.size] }, rate, channels, csd)
        }
    }

    private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    /** Strips the ADTS headers of [name]: the raw access units back to back, and each one's length. */
    fun aac(name: String): Aac {
        val d = bytes(name)
        val out = ByteArrayOutputStream()
        val sizes = ArrayList<Int>()
        var p = 0
        var rate = 0
        var ch = 0
        var profile = 0
        var sfIndex = 0
        while (p + 7 <= d.size) {
            check((d[p].toInt() and 0xFF) == 0xFF && (d[p + 1].toInt() and 0xF0) == 0xF0) { "no ADTS sync at $p" }
            val protectionAbsent = d[p + 1].toInt() and 1
            profile = (d[p + 2].toInt() ushr 6) and 3
            sfIndex = (d[p + 2].toInt() ushr 2) and 0xF
            ch = ((d[p + 2].toInt() and 1) shl 2) or ((d[p + 3].toInt() ushr 6) and 3)
            val len = ((d[p + 3].toInt() and 3) shl 11) or ((d[p + 4].toInt() and 0xFF) shl 3) or ((d[p + 5].toInt() ushr 5) and 7)
            check(d[p + 6].toInt() and 3 == 0) { "more than one raw block per ADTS frame" }
            val header = if (protectionAbsent == 1) 7 else 9
            out.write(d, p + header, len - header)
            sizes += len - header
            rate = RATES[sfIndex]
            p += len
        }
        val objectType = profile + 1
        val csd = byteArrayOf(((objectType shl 3) or (sfIndex ushr 1)).toByte(), (((sfIndex and 1) shl 7) or (ch shl 3)).toByte())
        return Aac(out.toByteArray(), sizes.toIntArray(), rate, ch, csd)
    }

    val ALL_AAC = listOf(
        "aac_48k_mono_ff.adts", "aac_48k_stereo_ff.adts", "aac_44k_stereo_ff.adts",
        "aac_16k_mono_ff.adts", "aac_48k_stereo_at.adts", "aac_44k_mono_at.adts",
    )
}
