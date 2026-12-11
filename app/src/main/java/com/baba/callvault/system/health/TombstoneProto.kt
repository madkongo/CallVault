/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import java.io.InputStream

/**
 * A streaming, bounded reader of the tombstone protobuf Android hands over for a native crash (G12-B, design W3-G12 §3.4,
 * N2-092). Only the fields the report shows are held; every other field is read and thrown away as it streams past.
 *
 * Pinned (the fixer's report holds the sources): `platform/system/core/debuggerd/proto/tombstone.proto` at
 * `android-12.0.0_r1` (API 31), `android-16.0.0_r4` (targetSdk 36) and `android-17.0.0_r1` give every kept field the same
 * number and type: Tombstone `build_fingerprint` 2, `revision` 3, `timestamp` 4 (strings), `pid` 5, `tid` 6, `uid` 7
 * (uint32), `signal_info` 10, `abort_message` 14, `causes` 15, `threads` 16 (`map<uint32, Thread>`: entry key 1, value 2);
 * Signal `number` 1 and `code` 3 (int32: a negative one is a 10-byte varint), `name` 2, `code_name` 4,
 * `has_fault_address` 8, `fault_address` 9 (uint64); Cause `human_readable` 1; Thread `id` 1, `name` 2,
 * `current_backtrace` 4; BacktraceFrame `rel_pc` 1, `function_name` 4, `function_offset` 5, `file_name` 6, `build_id` 8.
 *
 * Wire types 0, 1, 2 and 5 are read or skipped; 3 and 4 (groups) or any other end the read as truncated. So do a length past
 * the bytes left, a nesting deeper than [Limits.maxDepth], more than [Limits.maxFields] fields or [Limits.maxMapEntries]
 * threads. The read stops at [Limits.capBytes]. A truncated read keeps what it had.
 */
object TombstoneProto {

    /** The bounds (security M5). Internal so a test can lower one to reach it. */
    data class Limits(
        val capBytes: Int = 4 * 1024 * 1024,
        val maxDepth: Int = 4,
        val maxFields: Int = 20_000,
        val maxMapEntries: Int = 2_000,
        val maxStringBytes: Int = 4 * 1024,
        val maxFrames: Int = 512,
    )

    data class Frame(val relPc: Long, val function: String?, val functionOffset: Long, val file: String?, val buildId: String?)

    data class SignalInfo(val number: Int, val name: String?, val code: Int, val codeName: String?, val faultAddress: Long?)

    /**
     * What was kept. [truncated] says why the read ended early (null when it read the whole message); [capped] when it was
     * the size cap. [threadFound] is false when the crashing thread was not among the threads read.
     */
    data class Tombstone(
        val fingerprint: String? = null,
        val revision: String? = null,
        val timestamp: String? = null,
        val pid: Int? = null,
        val tid: Int? = null,
        val uid: Int? = null,
        val signal: SignalInfo? = null,
        val abortMessage: String? = null,
        val causes: List<String> = emptyList(),
        val threadName: String? = null,
        val frames: List<Frame> = emptyList(),
        val framesLeftOut: Int = 0,
        val threadFound: Boolean = false,
        val truncated: String? = null,
        val capped: Boolean = false,
    )

    /** Reads [input] to its end or a limit. Never throws for bad input; an I/O error is a truncation. */
    fun parse(input: InputStream, limits: Limits = Limits()): Tombstone {
        val reader = WireReader(input, limits)
        val state = State()
        val reason = try {
            readTombstone(reader, state, limits)
            null
        } catch (t: Truncated) {
            t.reason
        } catch (e: java.io.IOException) {
            "read failed (${e.javaClass.simpleName})"
        }
        return state.toTombstone(reason, reader.capped)
    }

    private class Truncated(val reason: String) : Exception(reason, null, false, false)

    private class State {
        var t = Tombstone()
        val causes = ArrayList<String>()
        var thread: ThreadRead? = null
        fun toTombstone(reason: String?, capped: Boolean) = t.copy(
            causes = causes.toList(),
            threadName = thread?.name,
            frames = thread?.frames?.toList().orEmpty(),
            framesLeftOut = thread?.framesLeftOut ?: 0,
            threadFound = thread != null,
            truncated = reason,
            capped = capped,
        )
    }

    private class ThreadRead(var id: Int? = null, var name: String? = null, val frames: ArrayList<Frame> = ArrayList(), var framesLeftOut: Int = 0)

    private fun readTombstone(r: WireReader, s: State, limits: Limits) {
        var mapEntries = 0
        r.message(depth = 1, end = Long.MAX_VALUE) { field, wire ->
            when {
                field == 2 && wire == WIRE_LEN -> s.t = s.t.copy(fingerprint = r.string())
                field == 3 && wire == WIRE_LEN -> s.t = s.t.copy(revision = r.string())
                field == 4 && wire == WIRE_LEN -> s.t = s.t.copy(timestamp = r.string())
                field == 5 && wire == WIRE_VARINT -> s.t = s.t.copy(pid = r.varint().toInt())
                field == 6 && wire == WIRE_VARINT -> s.t = s.t.copy(tid = r.varint().toInt())
                field == 7 && wire == WIRE_VARINT -> s.t = s.t.copy(uid = r.varint().toInt())
                field == 10 && wire == WIRE_LEN -> s.t = s.t.copy(signal = readSignal(r, 2))
                field == 14 && wire == WIRE_LEN -> s.t = s.t.copy(abortMessage = r.string())
                field == 15 && wire == WIRE_LEN -> readCause(r, 2)?.let { s.causes += it }
                field == 16 && wire == WIRE_LEN -> {
                    if (++mapEntries > limits.maxMapEntries) throw Truncated("more than ${limits.maxMapEntries} threads")
                    readThreadEntry(r, s, 2)
                }
                else -> r.skip(wire)
            }
        }
    }

    private fun readSignal(r: WireReader, depth: Int): SignalInfo {
        var number = 0
        var name: String? = null
        var code = 0
        var codeName: String? = null
        var hasFault = false
        var fault = 0L
        r.message(depth, r.lengthEnd()) { field, wire ->
            when {
                field == 1 && wire == WIRE_VARINT -> number = r.varint().toInt()
                field == 2 && wire == WIRE_LEN -> name = r.string()
                field == 3 && wire == WIRE_VARINT -> code = r.varint().toInt()
                field == 4 && wire == WIRE_LEN -> codeName = r.string()
                field == 8 && wire == WIRE_VARINT -> hasFault = r.varint() != 0L
                field == 9 && wire == WIRE_VARINT -> fault = r.varint()
                else -> r.skip(wire)
            }
        }
        return SignalInfo(number, name, code, codeName, if (hasFault) fault else null)
    }

    private fun readCause(r: WireReader, depth: Int): String? {
        var text: String? = null
        r.message(depth, r.lengthEnd()) { field, wire ->
            if (field == 1 && wire == WIRE_LEN) text = r.string() else r.skip(wire)
        }
        return text
    }

    /**
     * One `threads` map entry. Maps have no fixed order, so the key may follow the value: a Thread is read into a candidate
     * and kept only when its key, or its own id, is the crash's tid. A thread seen before the tid is known is not kept.
     */
    private fun readThreadEntry(r: WireReader, s: State, depth: Int) {
        var key: Int? = null
        var candidate: ThreadRead? = null
        r.message(depth, r.lengthEnd()) { field, wire ->
            when {
                field == 1 && wire == WIRE_VARINT -> key = r.varint().toInt()
                field == 2 && wire == WIRE_LEN -> {
                    val wanted = s.thread == null && s.t.tid != null
                    if (wanted) candidate = readThread(r, depth + 1) else r.skip(wire)
                }
                else -> r.skip(wire)
            }
        }
        val c = candidate ?: return
        val tid = s.t.tid ?: return
        if (key == tid || (key == null && c.id == tid)) s.thread = c
    }

    private fun readThread(r: WireReader, depth: Int): ThreadRead {
        val t = ThreadRead()
        r.message(depth, r.lengthEnd()) { field, wire ->
            when {
                field == 1 && wire == WIRE_VARINT -> t.id = r.varint().toInt()
                field == 2 && wire == WIRE_LEN -> t.name = r.string()
                field == 4 && wire == WIRE_LEN -> {
                    if (t.frames.size < r.limits.maxFrames) t.frames += readFrame(r, depth + 1) else { t.framesLeftOut++; r.skip(wire) }
                }
                else -> r.skip(wire)
            }
        }
        return t
    }

    private fun readFrame(r: WireReader, depth: Int): Frame {
        var relPc = 0L
        var function: String? = null
        var offset = 0L
        var file: String? = null
        var buildId: String? = null
        r.message(depth, r.lengthEnd()) { field, wire ->
            when {
                field == 1 && wire == WIRE_VARINT -> relPc = r.varint()
                field == 4 && wire == WIRE_LEN -> function = r.string()
                field == 5 && wire == WIRE_VARINT -> offset = r.varint()
                field == 6 && wire == WIRE_LEN -> file = r.string()?.substringAfterLast('/')
                field == 8 && wire == WIRE_LEN -> buildId = r.string()
                else -> r.skip(wire)
            }
        }
        return Frame(relPc, function, offset, file, buildId)
    }

    internal const val WIRE_VARINT = 0
    internal const val WIRE_I64 = 1
    internal const val WIRE_LEN = 2
    internal const val WIRE_I32 = 5

    /** The protobuf wire format over a stream, counting every byte against the cap. */
    private class WireReader(private val input: InputStream, val limits: Limits) {
        var position = 0L
            private set
        var capped = false
            private set
        private var fields = 0
        private var pendingLength = -1L
        private val scratch = ByteArray(SKIP_CHUNK)

        private fun byte(): Int {
            if (position >= limits.capBytes) {
                capped = true
                throw Truncated("cap of ${limits.capBytes / (1024 * 1024)} MB reached")
            }
            val b = input.read()
            if (b < 0) throw EndOfInput
            position++
            return b
        }

        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (shift < MAX_VARINT_BITS) {
                val b = byte()
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
            throw Truncated("a varint longer than 10 bytes")
        }

        /** Reads a message's fields until [end] (or the input's end at the top level), calling [onField] for each. */
        fun message(depth: Int, end: Long, onField: (field: Int, wire: Int) -> Unit) {
            if (depth > limits.maxDepth) throw Truncated("nested deeper than ${limits.maxDepth}")
            while (position < end) {
                val tag = try {
                    varint()
                } catch (_: EndOfInputSignal) {
                    if (end == Long.MAX_VALUE) return
                    throw Truncated("the input ended inside a message")
                }
                if (++fields > limits.maxFields) throw Truncated("more than ${limits.maxFields} fields")
                val wire = (tag and 0x7).toInt()
                val field = (tag ushr 3).toInt()
                if (wire != WIRE_VARINT && wire != WIRE_I64 && wire != WIRE_LEN && wire != WIRE_I32) {
                    throw Truncated("wire type $wire (a group or unknown) in field $field")
                }
                if (wire == WIRE_LEN) {
                    val len = readGuarded { varint() }
                    if (len < 0 || position + len > end) throw Truncated("a length past the end of its message (field $field)")
                    pendingLength = len
                }
                readGuarded { onField(field, wire) }
                pendingLength = -1L
            }
            if (position > end) throw Truncated("a field ran past the end of its message")
        }

        /** The end offset of the length-delimited value about to be read. */
        fun lengthEnd(): Long {
            check(pendingLength >= 0)
            return position + pendingLength.also { pendingLength = -1L }
        }

        /** A kept string, cut to [Limits.maxStringBytes]; the rest of it is read and discarded. Malformed UTF-8 is replaced. */
        fun string(): String? {
            val len = pendingLength.also { pendingLength = -1L }
            check(len >= 0)
            val keep = minOf(len, limits.maxStringBytes.toLong()).toInt()
            val bytes = ByteArray(keep)
            for (i in 0 until keep) bytes[i] = byte().toByte()
            discard(len - keep)
            return String(bytes, Charsets.UTF_8)
        }

        /** Skips one value of [wire], reading and discarding its bytes: a skipped field is never held. */
        fun skip(wire: Int) {
            when (wire) {
                WIRE_VARINT -> varint()
                WIRE_I64 -> discard(8)
                WIRE_I32 -> discard(4)
                WIRE_LEN -> discard(pendingLength.also { pendingLength = -1L })
            }
        }

        private fun discard(count: Long) {
            var left = count
            while (left > 0) {
                if (position >= limits.capBytes) {
                    capped = true
                    throw Truncated("cap of ${limits.capBytes / (1024 * 1024)} MB reached")
                }
                val want = minOf(left, scratch.size.toLong(), limits.capBytes - position).toInt()
                val n = input.read(scratch, 0, want)
                if (n < 0) throw Truncated("the input ended inside a field")
                position += n
                left -= n
            }
        }

        private inline fun <T> readGuarded(block: () -> T): T = try {
            block()
        } catch (_: EndOfInputSignal) {
            throw Truncated("the input ended inside a field")
        }
    }

    private open class EndOfInputSignal : Exception(null, null, false, false)
    private object EndOfInput : EndOfInputSignal()

    private const val SKIP_CHUNK = 8 * 1024
    private const val MAX_VARINT_BITS = 70
}
