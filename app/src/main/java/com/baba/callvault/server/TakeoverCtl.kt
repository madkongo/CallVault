/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.nio.ByteBuffer

/**
 * The control pipe's records (G02-D2, design W5-G02-D2 r3.1 §3.4, M3). The PCM pipe carries raw PCM only; everything else
 * (the first frame's time, a gap, a restore hint, the end) travels here as fixed 24-byte records
 * `{type:int, streamFrame:long, a:long, b:int}`, big-endian, written BEFORE the PCM they refer to, so when the relay has read
 * PCM frame `s`, every event with `streamFrame <= s` is already readable.
 *
 * The decoder keeps a partial record for the next call (L1) and never parses half of one as invalid. An unknown type, a value out
 * of range or a record the decoder cannot place makes it [Decoder.invalid] for good (`CTL_INVALID`): the relay then stops.
 */
object TakeoverCtl {
    const val RECORD_BYTES = 24

    enum class GapKind { OVERRUN, DROP }
    enum class EndReason { STOP, READ_ERROR, APP_GONE }

    sealed class Event {
        abstract val streamFrame: Long

        /** The first PCM frame: its CLOCK_BOOTTIME instant, whether the recorder MEASURED it (else it is the reader's own clock), the shape. */
        data class First(val boottimeNs: Long, val measured: Boolean, val rate: Int, val channels: Int) : Event() { override val streamFrame = 0L }

        /** The recorder lost [frames] frames just before stream frame [streamFrame]. */
        data class Gap(override val streamFrame: Long, val frames: Long, val kind: GapKind) : Event()

        /** The platform restored or re-routed the capture: the both-sides gate re-arms. */
        data class Restored(override val streamFrame: Long) : Event()

        data class End(override val streamFrame: Long, val reason: EndReason) : Event()

        /**
         * The composite's far source changed just before stream frame [streamFrame] (G02-D3, design §4.2). [gapFrames] far frames had no audio and were zeros.
         * [sink]: the far channel is now the loopback sink (else VOICE_CALL's own far). [farChannel] is the far channel's index in the stream, so the app's
         * gate judges that channel. [carryHeard]: the far candidate had sound within the last 10 s (§4.4), so the level rule is already met.
         */
        data class Swapped(override val streamFrame: Long, val gapFrames: Long, val sink: Boolean, val farChannel: Int, val carryHeard: Boolean) : Event()
    }

    private const val T_FIRST = 1
    private const val T_GAP = 2
    private const val T_RESTORED = 3
    private const val T_END = 4
    private const val T_SWAPPED = 5

    fun encode(e: Event): ByteArray {
        val b = ByteBuffer.allocate(RECORD_BYTES)
        when (e) {
            is Event.First -> b.putInt(T_FIRST).putLong(0L).putLong(e.boottimeNs).putInt((if (e.measured) 1 else 0) or (e.channels shl 1) or (e.rate shl 4))
            is Event.Gap -> b.putInt(T_GAP).putLong(e.streamFrame).putLong(e.frames).putInt(e.kind.ordinal)
            is Event.Restored -> b.putInt(T_RESTORED).putLong(e.streamFrame).putLong(0L).putInt(0)
            is Event.Swapped -> b.putInt(T_SWAPPED).putLong(e.streamFrame).putLong(e.gapFrames).putInt((if (e.sink) 1 else 0) or (e.farChannel shl 1) or ((if (e.carryHeard) 1 else 0) shl 2))
            is Event.End -> b.putInt(T_END).putLong(e.streamFrame).putLong(e.reason.ordinal.toLong()).putInt(0)
        }
        return b.array()
    }

    /** Parses one whole record, or null when it is not valid. */
    fun decode(record: ByteArray, offset: Int = 0): Event? {
        if (record.size - offset < RECORD_BYTES) return null
        val b = ByteBuffer.wrap(record, offset, RECORD_BYTES)
        val type = b.int; val frame = b.long; val a = b.long; val extra = b.int
        if (frame < 0) return null
        return when (type) {
            T_FIRST -> {
                val rate = extra ushr 4; val channels = (extra ushr 1) and 0x7
                if (frame != 0L || rate !in 8_000..192_000 || channels !in 1..2) null else Event.First(a, (extra and 1) == 1, rate, channels)
            }
            T_GAP -> {
                val kind = GapKind.entries.getOrNull(extra) ?: return null
                if (a <= 0L || a > MAX_GAP_FRAMES) null else Event.Gap(frame, a, kind)
            }
            T_RESTORED -> Event.Restored(frame)
            T_END -> if (a in 0L..2L) EndReason.entries.getOrNull(a.toInt())?.let { Event.End(frame, it) } else null
            T_SWAPPED -> if (a !in 0L..MAX_GAP_FRAMES || extra !in 0..7) null
                else Event.Swapped(frame, a, (extra and 1) == 1, (extra ushr 1) and 1, ((extra ushr 2) and 1) == 1)
            else -> null
        }
    }

    /** A gap above this many frames (an hour at 192 kHz) is not a measurement. */
    private const val MAX_GAP_FRAMES = 192_000L * 3_600L

    /** Collects bytes as they arrive and yields whole records; a partial record waits for the next [feed]. */
    class Decoder {
        private val carry = ByteArray(RECORD_BYTES)
        private var held = 0

        /** True once a record could not be decoded; no later byte is read. */
        var invalid: Boolean = false
            private set

        /** Bytes of an unfinished record: non-zero at the end of the stream is `CTL_INVALID`. */
        val pendingBytes: Int get() = held

        fun feed(bytes: ByteArray, length: Int): List<Event> {
            if (invalid) return emptyList()
            val out = ArrayList<Event>()
            var i = 0
            while (i < length) {
                val take = minOf(RECORD_BYTES - held, length - i)
                System.arraycopy(bytes, i, carry, held, take)
                held += take; i += take
                if (held == RECORD_BYTES) {
                    held = 0
                    val e = decode(carry)
                    if (e == null) { invalid = true; return out }
                    out += e
                }
            }
            return out
        }
    }
}
