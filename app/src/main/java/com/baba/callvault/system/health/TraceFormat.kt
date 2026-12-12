/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.Locale

/**
 * What a native crash's trace is, and the lines the report may show of it (G12-B, design W3-G12 §3.4, N2-092).
 *
 * From API 31 `ApplicationExitInfo.getTraceInputStream()` for `REASON_CRASH_NATIVE` is a tombstone PROTOBUF (the AOSP
 * proto file says so in its own header from android-17.0.0_r1: "An app can get hold of these for any
 * `REASON_CRASH_NATIVE` instance of `android.app.ApplicationExitInfo`"; the B1 device run pins the first bytes). The old
 * code read it as UTF-8 text, found no `backtrace:` line and kept every line: up to 48 KB of decoded binary, registers and
 * memory included. On API 30 (minSdk) it is 📐 likely text or nothing; B1 on cv-a11 pins it.
 *
 * [probe] looks at the first [PROBE_BYTES] only, and assumes no field order: `arch` (field 1) is left out when it is 0
 * (ARM32), so any first field is accepted, and the test is field 2 (the build fingerprint) as printable text.
 */
object TraceFormat {

    enum class Kind { PROTO, TEXT, NONE, UNKNOWN }

    const val PROBE_BYTES = 64 * 1024

    /** The longest text tombstone read, in characters (as before this change). */
    const val TEXT_LIMIT_CHARS = 256 * 1024

    const val NO_TRACE = "(Android kept no trace for this exit)"
    const val CUT_AT_CAP = "(trace cut at 4 MB)"
    const val THREAD_NOT_REACHED = "crashing thread not reached before the cap"

    fun unknownLine(bytes: Int) = "(trace in an unknown format, $bytes bytes, not shown)"

    /** [head] is the stream's first bytes (at most [PROBE_BYTES]). */
    fun probe(head: ByteArray, length: Int = head.size): Kind = when {
        length <= 0 -> Kind.NONE
        isText(head, length) && hasTextMarker(head, length) -> Kind.TEXT
        holdsFingerprintField(head, length) -> Kind.PROTO
        else -> Kind.UNKNOWN
    }

    /**
     * The report's lines for one trace, every free-text value passed through [clean] (the export redactor): the caller
     * cleans again when it prints. Never the raw bytes of a trace whose format was not recognised.
     */
    fun lines(input: InputStream?, clean: (String) -> String): List<String> {
        if (input == null) return listOf(NO_TRACE)
        val head = ByteArray(PROBE_BYTES)
        val n = readFully(input, head)
        return when (probe(head, n)) {
            Kind.NONE -> listOf(NO_TRACE)
            Kind.UNKNOWN -> listOf(unknownLine(n + countRest(input)))
            Kind.TEXT -> {
                val text = String(head, 0, n, Charsets.UTF_8) + CrashTraceFilter.readBounded(input, TEXT_LIMIT_CHARS - n)
                CrashTraceFilter.headerAndBacktrace(text).lines().map(clean)
            }
            Kind.PROTO -> render(TombstoneProto.parse(SequenceInputStream(ByteArrayInputStream(head, 0, n), input)), clean)
        }
    }

    /** A parsed tombstone as a text tombstone's header and backtrace. */
    fun render(t: TombstoneProto.Tombstone, clean: (String) -> String): List<String> = buildList {
        t.fingerprint?.let { add("Build fingerprint: '${clean(printable(it))}'") }
        t.revision?.let { add("Revision: '${clean(printable(it))}'") }
        t.timestamp?.let { add("Timestamp: ${clean(printable(it))}") }
        add("pid: ${t.pid ?: "?"}, tid: ${t.tid ?: "?"}, uid: ${t.uid ?: "?"}")
        t.signal?.let { s ->
            add(
                "signal ${s.number} (${printable(s.name ?: "?")}), code ${s.code} (${printable(s.codeName ?: "?")})" +
                    (s.faultAddress?.let { ", fault addr 0x" + java.lang.Long.toHexString(it) } ?: ""),
            )
        }
        t.abortMessage?.let { add("Abort message: '${clean(printable(it))}'") }
        t.causes.forEach { add("Cause: ${clean(printable(it))}") }
        when {
            t.threadFound -> {
                add("Thread: ${t.threadName?.let { clean(printable(it)) } ?: "?"}")
                add("backtrace:")
                t.frames.forEachIndexed { i, f -> add(frameLine(i, f, clean)) }
                if (t.framesLeftOut > 0) add("      … ${t.framesLeftOut} more frames not kept")
            }
            t.capped || t.truncated != null -> add(THREAD_NOT_REACHED)
            else -> add("crashing thread not in the trace")
        }
        if (t.capped) add(CUT_AT_CAP) else t.truncated?.let { add("(trace read stopped early: $it)") }
    }

    /**
     * `#00 pc 4e8f0  libc.so (abort+164) (BuildId: <40 hex>)`. The pc is unpadded hex: the redactor reads a run of 12 or 16
     * hex as a MAC or an id, and a relative pc is a small offset. The build id is a typed hex value, printed only when it
     * is one; the redactor keeps 40 hex after `BuildId:` when the whole line is cleaned again at print.
     */
    private fun frameLine(i: Int, f: TombstoneProto.Frame, clean: (String) -> String): String = buildString {
        append(String.format(Locale.US, "      #%02d pc %x  ", i, f.relPc))
        append(f.file?.let { clean(printable(it)) } ?: "???")
        f.function?.let { append(" (").append(clean(printable(it))).append('+').append(f.functionOffset).append(')') }
        f.buildId?.takeIf { id -> id.length in 1..MAX_BUILD_ID && id.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } }
            ?.let { append(" (BuildId: ").append(it).append(')') }
    }

    private const val MAX_BUILD_ID = 64

    /** Control characters and anything outside printable text become `?`: a trace line is one line of text. */
    internal fun printable(s: String): String = buildString(s.length) {
        for (c in s) append(if (c == '\t' || (c >= ' ' && c != '\u007f' && !Character.isISOControl(c) && c != '�')) c else '?')
    }

    private fun readFully(input: InputStream, into: ByteArray): Int {
        var n = 0
        while (n < into.size) {
            val r = input.read(into, n, into.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    /** How many bytes are left, up to the 4 MB cap, discarded as counted. */
    private fun countRest(input: InputStream): Int {
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (total < TombstoneProto.Limits().capBytes) {
            val r = input.read(buf)
            if (r < 0) break
            total += r
        }
        return total
    }

    /** UTF-8 with no control character other than tab, line feed and carriage return. */
    private fun isText(b: ByteArray, n: Int): Boolean {
        for (i in 0 until n) {
            val c = b[i].toInt() and 0xFF
            if (c < 0x20 && c != 0x09 && c != 0x0A && c != 0x0D) return false
            if (c == 0x7F) return false
        }
        // endOfInput = false: a character split by the probe's cut is an underflow, not an error.
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return !decoder.decode(java.nio.ByteBuffer.wrap(b, 0, n), java.nio.CharBuffer.allocate(n), false).isError
    }

    private fun hasTextMarker(b: ByteArray, n: Int): Boolean {
        val s = String(b, 0, n, Charsets.UTF_8)
        return s.contains("backtrace:") || s.contains("*** *** ***")
    }

    /**
     * Whether the top-level fields of [b] parse cleanly up to field 2 (length-delimited, printable ASCII), within the
     * probe's bytes. Any first field is accepted; a bad wire type, a zero field number or a length past the head is "no".
     */
    internal fun holdsFingerprintField(b: ByteArray, n: Int): Boolean {
        var p = 0
        fun varint(): Long? {
            var result = 0L
            var shift = 0
            while (shift < 70) {
                if (p >= n) return null
                val v = b[p++].toInt() and 0xFF
                result = result or ((v and 0x7F).toLong() shl shift)
                if (v and 0x80 == 0) return result
                shift += 7
            }
            return null
        }
        while (p < n) {
            val tag = varint() ?: return false
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7).toInt()
            if (field <= 0) return false
            when (wire) {
                TombstoneProto.WIRE_VARINT -> varint() ?: return false
                TombstoneProto.WIRE_I64 -> p += 8
                TombstoneProto.WIRE_I32 -> p += 4
                TombstoneProto.WIRE_LEN -> {
                    val len = varint() ?: return false
                    if (len < 0 || p + len > n) return false
                    if (field == 2) return len > 0 && (p until p + len.toInt()).all { (b[it].toInt() and 0xFF) in 0x20..0x7E }
                    p += len.toInt()
                }
                else -> return false
            }
        }
        return false
    }
}
