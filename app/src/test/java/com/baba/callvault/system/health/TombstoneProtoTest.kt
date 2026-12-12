/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.utils.Redaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * G12-B (design W3-G12 §3.4, N2-092): the tombstone protobuf of a native crash is read field by field, bounded, and only
 * the header, the signal, the abort message, the causes and the crashing thread's frames are kept.
 *
 * The sample in `tombstone/synthetic_arm64.pb` is SYNTHETIC: encoded by hand from the public AOSP schema
 * (`platform/system/core/debuggerd/proto/tombstone.proto`, android-12.0.0_r1 to android-17.0.0_r1), with made-up private
 * values in the parts that must be dropped. The coordinator's device run B1 checks a real tombstone and adds it beside it.
 */
class TombstoneProtoTest {

    private val sample: ByteArray = checkNotNull(javaClass.classLoader?.getResourceAsStream("tombstone/synthetic_arm64.pb")).readBytes()
    private val clean: (String) -> String = { Redaction.clean(it, Redaction.Target.EXPORT, "0123456789abcdef") }

    private fun text(bytes: ByteArray) = TraceFormat.lines(ByteArrayInputStream(bytes), clean).joinToString("\n")

    @Test
    fun theSampleKeepsTheSignalTheAbortAndTheCrashingThreadsFrames() {
        val t = TombstoneProto.parse(ByteArrayInputStream(sample))
        assertNull(t.truncated)
        assertEquals(4242, t.pid)
        assertEquals(4250, t.tid)
        assertEquals(6, t.signal?.number)
        assertEquals(-6, t.signal?.code) // a negative int32 is a 10-byte varint
        assertEquals("CV:Recorder", t.threadName)
        assertEquals(listOf("abort", "_ZN8callvault8Recorder5startEv"), t.frames.map { it.function })
        assertEquals(listOf("libc.so", "libcallvault.so"), t.frames.map { it.file }) // the base name only
        val out = text(sample)
        assertTrue(out, out.contains("signal 6 (SIGABRT), code -6 (SI_TKILL)"))
        assertTrue(out, out.contains("      #00 pc 4e8f0  libc.so (abort+164) (BuildId: a87e1c3f5b2d4e6f8091a2b3c4d5e6f708192a3b)"))
        // The whole line survives the redactor again, as the report prints it.
        val line = out.lines().first { it.contains("#00 pc") }
        assertTrue(clean(line), clean(line).contains("pc 4e8f0  libc.so (abort+164) (BuildId: a87e1c3f5b2d4e6f8091a2b3c4d5e6f708192a3b)"))
        assertTrue(out, out.contains("#01 pc"))
        // B1's expectation: the abort message's path is the redactor's placeholder.
        assertTrue(out, out.contains("Abort message: 'FORTIFY: open: [path]"))
    }

    @Test
    fun registersMemoryMapsLogsFdsAndOtherThreadsNeverAppear() {
        val out = text(sample)
        listOf(
            "Dana", "Cohen", "0544557278", "secret", "x0", "dalvik", "untrusted_app", "base.apk", "call with",
            "Recordings", "Dana_secret_fn", "libother", "backtrace note", "main",
        ).forEach { assertFalse("kept '$it': $out", out.contains(it)) }
        assertFalse(out, out.any { it < ' ' && it != '\n' })
    }

    @Test
    fun aTruncatedSampleKeepsWhatWasRead() {
        val t = TombstoneProto.parse(ByteArrayInputStream(sample.copyOf(sample.size / 2)))
        assertNotNull(t.truncated)
        assertEquals("google/sdk_gphone64_arm64/emu64a:14/UE1A.230829.036.A1/11228894:userdebug/dev-keys", t.fingerprint)
        assertTrue(text(sample.copyOf(sample.size / 2)).contains("signal 6 (SIGABRT)"))
    }

    @Test
    fun aLengthPastTheEndAGroupAndTooManyFieldsEndTheRead() {
        val pastEnd = bytes { tag(2, 2); varint(500); raw("short".toByteArray()) }
        assertNotNull(TombstoneProto.parse(ByteArrayInputStream(pastEnd)).truncated)
        val group = bytes { tag(2, 2); varint(3); raw("abc".toByteArray()); tag(21, 3) }
        assertTrue(TombstoneProto.parse(ByteArrayInputStream(group)).truncated!!.contains("wire type 3"))
        val many = bytes { repeat(20_001) { tag(20, 0); varint(1) } }
        assertTrue(TombstoneProto.parse(ByteArrayInputStream(many)).truncated!!.contains("more than 20000 fields"))
        val mapEntries = bytes { tag(6, 0); varint(1); repeat(2_001) { tag(16, 2); varint(2); tag(1, 0); varint(2) } }
        assertTrue(TombstoneProto.parse(ByteArrayInputStream(mapEntries)).truncated!!.contains("more than 2000 threads"))
    }

    @Test
    fun theDepthLimitEndsTheRead() {
        // The parser descends at most to a frame (depth 4: tombstone, map entry, thread, frame). With the limit one lower,
        // the frame ends the read: a deeper structure than the limit is never followed.
        val t = TombstoneProto.parse(ByteArrayInputStream(sample), TombstoneProto.Limits(maxDepth = 3))
        assertTrue(t.truncated, t.truncated!!.contains("nested deeper than 3"))
    }

    @Test
    fun theCapStopsTheReadAndSaysTheThreadWasNotReached() {
        val t = TombstoneProto.parse(ByteArrayInputStream(sample), TombstoneProto.Limits(capBytes = 400))
        assertTrue(t.capped)
        assertFalse(t.threadFound)
        val lines = TraceFormat.render(t, clean)
        assertTrue(lines.toString(), TraceFormat.THREAD_NOT_REACHED in lines)
        assertTrue(lines.toString(), TraceFormat.CUT_AT_CAP in lines)
    }

    @Test
    fun theProbeAssumesNoFieldOrder() {
        assertEquals(TraceFormat.Kind.PROTO, TraceFormat.probe(sample))
        // arch (field 1) left out, as for ARM32: still a tombstone.
        val noArch = sample.copyOfRange(2, sample.size)
        assertEquals(TraceFormat.Kind.PROTO, TraceFormat.probe(noArch))
        // A field before the fingerprint that is not field 1.
        val other = bytes { tag(5, 0); varint(4242); tag(2, 2); varint(4); raw("fp/x".toByteArray()) }
        assertEquals(TraceFormat.Kind.PROTO, TraceFormat.probe(other))
    }

    @Test
    fun textNothingAndUnknownBytes() {
        val textTombstone = "*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***\nBuild fingerprint: 'x'\n" +
            "pid: 4242, tid: 4250, name: CV:Recorder  >>> com.baba.callvault <<<\nsignal 11 (SIGSEGV)\n    x0  0000000544557278  x1 0\n" +
            "backtrace:\n      #00 pc 000000000004e8f0  /apex/com.android.runtime/lib64/bionic/libc.so (abort+164)\n"
        assertEquals(TraceFormat.Kind.TEXT, TraceFormat.probe(textTombstone.toByteArray()))
        val out = text(textTombstone.toByteArray())
        assertTrue(out, out.contains("#00 pc"))
        assertFalse(out, out.contains("0544557278"))
        assertEquals(listOf(TraceFormat.NO_TRACE), TraceFormat.lines(null, clean))
        assertEquals(listOf(TraceFormat.NO_TRACE), TraceFormat.lines(ByteArrayInputStream(ByteArray(0)), clean))
        val junk = ByteArray(300) { (it * 37 + 3).toByte() }
        assertEquals(TraceFormat.Kind.UNKNOWN, TraceFormat.probe(junk))
        assertEquals(listOf("(trace in an unknown format, 300 bytes, not shown)"), TraceFormat.lines(ByteArrayInputStream(junk), clean))
    }

    private class Proto {
        val out = ByteArrayOutputStream()
        fun varint(n: Long) {
            var v = n
            while (true) {
                val b = (v and 0x7F).toInt()
                v = v ushr 7
                if (v == 0L) { out.write(b); return }
                out.write(b or 0x80)
            }
        }
        fun varint(n: Int) = varint(n.toLong())
        fun tag(field: Int, wire: Int) = varint((field shl 3) or wire)
        fun raw(b: ByteArray) = out.write(b)
    }

    private fun bytes(block: Proto.() -> Unit): ByteArray = Proto().apply(block).out.toByteArray()
}
