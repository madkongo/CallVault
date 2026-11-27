/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

/**
 * Finds where one raw AAC-LC access unit (`raw_data_block()`, ISO/IEC 14496-3 §4.4.2) ends, by parsing it to `ID_END` (G02-E §3c).
 *
 * A raw access unit has no length field, so the only way to split MediaMuxer's mdat back into samples, when no journal says the
 * lengths, is to parse every element. Nothing is dequantised: only the bits are counted.
 *
 * **Hard bounds (L5):** a frame is at most [MAX_FRAME_BYTES]; every loop is capped by `max_sfb`, the window count and the element
 * cap; reading past the end returns [TRUNCATED] and a syntax error [INVALID], never an exception; no allocation per frame.
 *
 * **Not supported:** a coupling channel element (CCE), main/SSR/LTP tools (a predictor or gain-control flag set). Each is
 * [INVALID]. CallVault's encoders write AAC-LC with SCE/CPE (+ FIL, DSE): a CCE frame makes the walk fail, the raw is kept and
 * the card is shown, never a wrong publish.
 *
 * Not thread-safe: one parser per walk.
 */
internal class AacRawParser private constructor(private val longSwb: IntArray, private val shortSwb: IntArray) {

    private var buf: ByteArray = EMPTY
    private var bit = 0L
    private var endBit = 0L
    private var overrun = false
    private var bad = false

    /** Channels of the first element of the last frame parsed (SCE/LFE 1, CPE 2); 0 when none. */
    var firstElementChannels: Int = 0
        private set

    /** Total channels of the last frame parsed. */
    var channels: Int = 0
        private set

    // Per-ICS scratch, sized for the largest window layout; reused, never allocated per frame.
    private val sectCb = IntArray(MAX_GROUPS * MAX_SFB)
    private val groupLen = IntArray(MAX_GROUPS)

    /**
     * The length in bytes of the access unit at [offset] (data ends at [end]), or [INVALID] (a syntax error: not AAC-LC at this
     * rate) or [TRUNCATED] (it runs past [end]).
     */
    fun frameLength(data: ByteArray, offset: Int, end: Int): Int {
        if (offset < 0 || offset >= end || end > data.size) return TRUNCATED
        buf = data
        bit = offset * 8L
        endBit = minOf(end.toLong(), offset.toLong() + MAX_FRAME_BYTES) * 8L
        val capByEnd = end.toLong() - offset > MAX_FRAME_BYTES
        overrun = false
        bad = false
        firstElementChannels = 0
        channels = 0
        var elements = 0
        while (elements++ <= MAX_ELEMENTS) {
            val id = read(3)
            if (overrun) return if (capByEnd) INVALID else TRUNCATED
            when (id) {
                ID_SCE, ID_LFE -> { read(4); ics(commonWindow = false); noteChannels(1) }
                ID_CPE -> { read(4); cpe(); noteChannels(2) }
                ID_CCE -> return INVALID
                ID_DSE -> dse(offset)
                ID_PCE -> pce(offset)
                ID_FIL -> fil()
                ID_END -> {
                    if (overrun) return if (capByEnd) INVALID else TRUNCATED
                    if (channels == 0) return INVALID
                    val bytes = ((bit - offset * 8L + 7) / 8).toInt()
                    return if (bytes in 1..MAX_FRAME_BYTES) bytes else INVALID
                }
            }
            if (bad) return INVALID
            if (overrun) return if (capByEnd) INVALID else TRUNCATED
        }
        return INVALID // more elements than any AAC-LC frame has
    }

    private fun noteChannels(n: Int) {
        if (firstElementChannels == 0) firstElementChannels = n
        channels += n
    }

    private fun read(n: Int): Int {
        if (n == 0) return 0
        if (bit + n > endBit) { overrun = true; bit = endBit; return 0 }
        var v = 0
        var b = bit
        repeat(n) {
            val byte = buf[(b ushr 3).toInt()].toInt()
            v = (v shl 1) or ((byte ushr (7 - (b and 7).toInt())) and 1)
            b++
        }
        bit = b
        return v
    }

    private fun skip(bits: Long) {
        if (bits < 0 || bit + bits > endBit) { overrun = true; bit = endBit } else bit += bits
    }

    private fun byteAlign(fromByte: Int) {
        val rel = (bit - fromByte * 8L) % 8
        if (rel != 0L) skip(8 - rel)
    }

    // ---- elements -------------------------------------------------------------------------------------------------------

    /** Window layout of the current ICS, set by [icsInfo]. */
    private var eightShort = false
    private var maxSfb = 0
    private var numGroups = 1

    private fun cpe() {
        val common = read(1) == 1
        if (common) {
            if (!icsInfo()) return
            val ms = read(2)
            if (ms == 3) { bad = true; return }
            if (ms == 1) skip(maxSfb.toLong() * numGroups)
        }
        ics(common)
        if (bad || overrun) return
        ics(common)
    }

    private fun ics(commonWindow: Boolean) {
        read(8) // global_gain
        if (!commonWindow && !icsInfo()) return
        if (!sectionData()) return
        if (!scaleFactorData()) return
        if (read(1) == 1) { // pulse_data_present
            if (eightShort) { bad = true; return }
            val n = read(2) + 1
            read(6)
            skip(n * 9L)
        }
        if (read(1) == 1) tnsData() // tns_data_present
        if (read(1) == 1) { bad = true; return } // gain_control_data_present: SSR only
        spectralData()
    }

    /** False (and [bad]) on a layout AAC-LC at this rate cannot have. */
    private fun icsInfo(): Boolean {
        if (read(1) != 0) { bad = true; return false } // ics_reserved_bit
        val seq = read(2)
        read(1) // window_shape
        eightShort = seq == EIGHT_SHORT
        if (eightShort) {
            maxSfb = read(4)
            val grouping = read(7)
            numGroups = 0
            var len = 1
            for (i in 6 downTo 0) {
                if ((grouping ushr i) and 1 == 1) len++ else { groupLen[numGroups++] = len; len = 1 }
            }
            groupLen[numGroups++] = len
            if (maxSfb > shortSwb.size - 1) { bad = true; return false }
        } else {
            maxSfb = read(6)
            numGroups = 1
            groupLen[0] = 1
            if (maxSfb > longSwb.size - 1) { bad = true; return false }
            if (read(1) == 1) { bad = true; return false } // predictor_data_present: Main/LTP only
        }
        return true
    }

    private fun sectionData(): Boolean {
        val lenBits = if (eightShort) 3 else 5
        val esc = (1 shl lenBits) - 1
        for (g in 0 until numGroups) {
            var k = 0
            var guard = 0
            while (k < maxSfb) {
                if (guard++ > MAX_SFB || overrun) { bad = !overrun; return false }
                val cb = read(4)
                if (cb == RESERVED_HCB) { bad = true; return false }
                var len = 0
                var incr = read(lenBits)
                var steps = 0
                while (incr == esc) {
                    if (steps++ > MAX_SFB || overrun) { bad = !overrun; return false }
                    len += incr
                    incr = read(lenBits)
                }
                len += incr
                if (len == 0 && !overrun) { bad = true; return false }
                if (k + len > maxSfb) { bad = true; return false }
                for (s in k until k + len) sectCb[g * MAX_SFB + s] = cb
                k += len
            }
        }
        return true
    }

    private fun scaleFactorData(): Boolean {
        var noiseFirst = true
        for (g in 0 until numGroups) {
            for (sfb in 0 until maxSfb) {
                when (sectCb[g * MAX_SFB + sfb]) {
                    ZERO_HCB -> Unit
                    NOISE_HCB -> if (noiseFirst) { noiseFirst = false; read(9) } else if (sf() < 0) return false
                    INTENSITY_HCB, INTENSITY_HCB2 -> if (sf() < 0) return false
                    else -> if (sf() < 0) return false
                }
                if (overrun) return false
            }
        }
        return true
    }

    private fun sf(): Int {
        val v = decode(SF_TREE)
        if (v < 0) bad = true
        return v
    }

    private fun tnsData() {
        val windows = if (eightShort) 8 else 1
        val nFiltBits = if (eightShort) 1 else 2
        val lengthBits = if (eightShort) 4 else 6
        val orderBits = if (eightShort) 3 else 5
        for (w in 0 until windows) {
            val nFilt = read(nFiltBits)
            if (nFilt == 0) continue
            val coefRes = read(1)
            for (f in 0 until nFilt) {
                read(lengthBits)
                val order = read(orderBits)
                if (order == 0) continue
                if (order > MAX_TNS_ORDER) { bad = true; return }
                read(1) // direction
                val compress = read(1)
                skip(order.toLong() * (coefRes + 3 - compress))
            }
            if (overrun) return
        }
    }

    private fun spectralData() {
        val swb = if (eightShort) shortSwb else longSwb
        for (g in 0 until numGroups) {
            for (sfb in 0 until maxSfb) {
                val cb = sectCb[g * MAX_SFB + sfb]
                if (cb == ZERO_HCB || cb >= NOISE_HCB) continue
                val coefs = (swb[sfb + 1] - swb[sfb]) * groupLen[g]
                val dim = if (cb < FIRST_PAIR_HCB) 4 else 2
                var i = 0
                while (i < coefs) {
                    if (!codeword(cb)) return
                    i += dim
                }
            }
        }
    }

    /** One spectral codeword of book [cb], with its sign bits and escapes. False (and [bad] or [overrun]) on failure. */
    private fun codeword(cb: Int): Boolean {
        val idx = decode(SPECTRAL_TREES[cb])
        if (idx < 0) { if (!overrun) bad = true; return false }
        when (cb) {
            1, 2, 5, 6 -> Unit // signed books: the sign is in the codeword
            3, 4 -> { // unsigned quads, values 0..2
                var signs = 0
                if (idx / 27 != 0) signs++
                if ((idx / 9) % 3 != 0) signs++
                if ((idx / 3) % 3 != 0) signs++
                if (idx % 3 != 0) signs++
                skip(signs.toLong())
            }
            7, 8, 9, 10 -> {
                val mod = if (cb <= 8) 8 else 13
                var signs = 0
                if (idx / mod != 0) signs++
                if (idx % mod != 0) signs++
                skip(signs.toLong())
            }
            ESC_HCB -> {
                val y = idx / 17
                val z = idx % 17
                var signs = 0
                if (y != 0) signs++
                if (z != 0) signs++
                skip(signs.toLong())
                if (y == ESC_FLAG && !escape()) return false
                if (z == ESC_FLAG && !escape()) return false
            }
        }
        return !overrun && !bad
    }

    private fun escape(): Boolean {
        var n = 0
        while (read(1) == 1) {
            if (overrun) return false
            if (++n > MAX_ESC_PREFIX) { bad = true; return false }
        }
        skip(n + 4L)
        return !overrun
    }

    private fun dse(auStart: Int) {
        read(4)
        val align = read(1) == 1
        var count = read(8)
        if (count == 255) count += read(8)
        if (align) byteAlign(auStart)
        skip(count * 8L)
    }

    private fun fil() {
        var count = read(4)
        if (count == 15) count += read(8) - 1
        skip(count * 8L)
    }

    private fun pce(auStart: Int) {
        read(4); read(2); read(4) // tag, object type, sampling index
        val front = read(4); val side = read(4); val back = read(4)
        val lfe = read(2); val assoc = read(3); val cc = read(4)
        if (read(1) == 1) read(4) // mono mixdown
        if (read(1) == 1) read(4) // stereo mixdown
        if (read(1) == 1) read(3) // matrix mixdown
        skip((front + side + back) * 5L + lfe * 4L + assoc * 4L + cc * 5L)
        byteAlign(auStart)
        val comment = read(8)
        skip(comment * 8L)
    }

    /** Walks [tree] one bit at a time; the leaf's index, or -1 for a missing branch. */
    private fun decode(tree: IntArray): Int {
        var node = 0
        var depth = 0
        while (depth++ <= MAX_CODE_BITS) {
            val next = tree[node * 2 + read(1)]
            if (overrun) return -1
            if (next == NONE) return -1
            if (next < 0) return -next - 1
            node = next
        }
        return -1 // longer than any codeword
    }

    /** Result of [walk]. */
    class Walk(
        /** Each frame's offset and length, in file order. */
        val offsets: LongArray,
        val lengths: IntArray,
        val count: Int,
        /** Bytes skipped by a resync, or left after a failed one. More than 0 is a PARTIAL repair. */
        val lostBytes: Long,
        /** Bytes of a last frame cut short by the kill (it runs past the end): dropped, as the half-written sample. */
        val tailBytes: Long,
        /** Channels of the first frame's first element; 0 when no frame parsed. */
        val channels: Int,
        /** True when [walk] stopped because [shouldStop] said so. */
        val stopped: Boolean,
    )

    /**
     * Walks every frame in `[start, end)` of [data]. An invalid frame starts a resync: up to [RESYNC_WINDOW] bytes ahead, the
     * first offset where [RESYNC_RUN] frames parse in a row; the bytes skipped are lost. No resync ends the walk there and the
     * rest is lost. A frame that runs past [end] at the very end is the half-written sample ([Walk.tailBytes]), not loss.
     * [shouldStop] is asked every [STOP_CHECK_FRAMES] frames (a call starting, the attempt's bound).
     */
    fun walk(
        data: ByteArray, start: Int, end: Int, channels: Int = 0, maxFrames: Int = Int.MAX_VALUE, shouldStop: () -> Boolean = { false },
    ): Walk {
        var offsets = LongArray(1024)
        var lengths = IntArray(1024)
        var n = 0
        var pos = start
        var lost = 0L
        var tail = 0L
        var firstChannels = 0
        var stopped = false
        while (pos < end && n < maxFrames) {
            if (n % STOP_CHECK_FRAMES == 0 && n > 0 && shouldStop()) { stopped = true; break }
            val len = checked(data, pos, end, channels)
            if (len > 0) {
                if (n == AacRawParser.MAX_FRAMES) { lost += end - pos; break } // a bound no real call reaches (over 24 h at 48 kHz)
                if (n == offsets.size) { offsets = offsets.copyOf(minOf(n * 2, AacRawParser.MAX_FRAMES)); lengths = lengths.copyOf(minOf(n * 2, AacRawParser.MAX_FRAMES)) }
                if (n == 0) firstChannels = firstElementChannels
                offsets[n] = pos.toLong(); lengths[n] = len; n++
                pos += len
                continue
            }
            if (len == TRUNCATED && end - pos <= MAX_FRAME_BYTES) { tail = (end - pos).toLong(); break }
            val resync = resync(data, pos + 1, end, channels)
            if (resync < 0) { lost += (end - pos).toLong(); break }
            lost += (resync - pos).toLong()
            pos = resync
        }
        return Walk(offsets, lengths, n, lost, tail, firstChannels, stopped)
    }

    /** [frameLength], with a frame of another channel count than [channels] (when > 0) read as [INVALID]. */
    fun checked(data: ByteArray, pos: Int, end: Int, channels: Int): Int {
        val len = frameLength(data, pos, end)
        return if (len > 0 && channels > 0 && this.channels != channels) INVALID else len
    }

    private fun resync(data: ByteArray, from: Int, end: Int, channels: Int): Int {
        val last = minOf(end - 1, from + RESYNC_WINDOW)
        for (q in from..last) {
            var p = q
            var ok = 0
            while (ok < RESYNC_RUN) {
                val len = checked(data, p, end, channels)
                if (len <= 0) break
                p += len; ok++
            }
            if (ok == RESYNC_RUN) return q
        }
        return -1
    }

    companion object {
        const val INVALID = -1
        const val TRUNCATED = -2
        const val MAX_FRAME_BYTES = 1536
        /** The most frames a walk keeps: over 24 h at 48 kHz (4,050,000). Past it the rest is counted as lost, never an OOM. */
        const val MAX_FRAMES = 4_200_000
        const val RESYNC_WINDOW = 8 * 1024
        const val RESYNC_RUN = 10
        const val STOP_CHECK_FRAMES = 500

        /** The rates a candidate config may have (§3c.2). */
        val CANDIDATE_RATES = intArrayOf(48_000, 44_100, 32_000, 24_000, 16_000, 8_000)

        private const val ID_SCE = 0
        private const val ID_CPE = 1
        private const val ID_CCE = 2
        private const val ID_LFE = 3
        private const val ID_DSE = 4
        private const val ID_PCE = 5
        private const val ID_FIL = 6
        private const val ID_END = 7
        private const val EIGHT_SHORT = 2
        private const val ZERO_HCB = 0
        private const val FIRST_PAIR_HCB = 5
        private const val ESC_HCB = 11
        private const val RESERVED_HCB = 12
        private const val NOISE_HCB = 13
        private const val INTENSITY_HCB2 = 14
        private const val INTENSITY_HCB = 15
        private const val ESC_FLAG = 16
        private const val MAX_ESC_PREFIX = 8
        private const val MAX_TNS_ORDER = 12
        private const val MAX_SFB = 64
        private const val MAX_GROUPS = 8
        private const val MAX_ELEMENTS = 16
        private const val MAX_CODE_BITS = 20
        private const val NONE = 0
        private val EMPTY = ByteArray(0)

        /** A binary tree as child pairs: index 2n / 2n+1 = node n's 0 / 1 child; > 0 a node, < 0 a leaf -(index+1), 0 none. */
        private fun tree(codes: IntArray, bits: IntArray): IntArray {
            var t = IntArray(512)
            var nodes = 1
            for (i in codes.indices) {
                var node = 0
                for (b in bits[i] - 1 downTo 0) {
                    val dir = (codes[i] ushr b) and 1
                    val slot = node * 2 + dir
                    if (b == 0) { t[slot] = -(i + 1); break }
                    if (t[slot] <= 0) {
                        if (nodes * 2 + 2 > t.size) t = t.copyOf(t.size * 2)
                        t[slot] = nodes++
                    }
                    node = t[slot]
                }
            }
            return t.copyOf(nodes * 2)
        }

        private val SF_TREE = tree(AacTables.SF_CODES, AacTables.SF_BITS)
        private val SPECTRAL_TREES: Array<IntArray> = arrayOf(
            IntArray(0),
            tree(AacTables.CODES1, AacTables.BITS1), tree(AacTables.CODES2, AacTables.BITS2),
            tree(AacTables.CODES3, AacTables.BITS3), tree(AacTables.CODES4, AacTables.BITS4),
            tree(AacTables.CODES5, AacTables.BITS5), tree(AacTables.CODES6, AacTables.BITS6),
            tree(AacTables.CODES7, AacTables.BITS7), tree(AacTables.CODES8, AacTables.BITS8),
            tree(AacTables.CODES9, AacTables.BITS9), tree(AacTables.CODES10, AacTables.BITS10),
            tree(AacTables.CODES11, AacTables.BITS11),
        )

        /** A parser for [rate]; null for a rate AAC-LC has no tables for here. 44.1 and 48 kHz get the same tables. */
        fun forRate(rate: Int): AacRawParser? = when (rate) {
            48_000, 44_100 -> AacRawParser(AacTables.SWB_1024_48, AacTables.SWB_128_48)
            32_000 -> AacRawParser(AacTables.SWB_1024_32, AacTables.SWB_128_48)
            24_000, 22_050 -> AacRawParser(AacTables.SWB_1024_24, AacTables.SWB_128_24)
            16_000, 12_000, 11_025 -> AacRawParser(AacTables.SWB_1024_16, AacTables.SWB_128_16)
            8_000 -> AacRawParser(AacTables.SWB_1024_8, AacTables.SWB_128_8)
            else -> null
        }
    }
}
