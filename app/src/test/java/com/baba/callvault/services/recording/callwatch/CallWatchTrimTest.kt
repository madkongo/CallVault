/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callwatch

import com.baba.callvault.services.recording.callwatch.CallWatchTrim.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * rv-callwatch-fix1 §7(a): the after-call quiet tail is cut at adoption, only for a quiet-rule end after IDLE with a 5–60 s tail, once, and
 * any failure leaves the recording as it was. The media is a fake over plain files where 1 byte = 1 ms of audio.
 */
class CallWatchTrimTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Media(var failCut: Boolean = false, var cutOff: Long = 0) : CallWatchTrim.Media {
        var cuts = 0
        override fun durationMs(file: File): Long? = if (file.exists()) file.length() else null
        override fun cut(src: File, endMs: Long, out: File) {
            cuts++
            if (failCut) throw java.io.IOException("muxer")
            out.writeBytes(src.readBytes().copyOf((endMs + cutOff).toInt()))
        }
    }

    private val idle = mapOf("start_wall" to "1700000000000", "end_cause" to "idle", "tail_ms" to "35000")
    private val failures = mutableListOf<Throwable>()

    private fun call(lengthMs: Int): File = tmp.newFolder().also { File(it, "s1.audio").writeBytes(ByteArray(lengthMs) { 1 }) }

    @Test fun `a quiet-rule end is cut to 2 s after the hang-up`() {
        val dir = call(95_000)
        assertEquals(Outcome.TRIMMED, CallWatchTrim.apply(dir, "s1", idle, Media()) { failures += it })
        assertEquals(62_000L, File(dir, "s1.audio").length()) // 95 s - (35 s - 2 s)
        assertFalse(File(dir, "s1.cut").exists())
        assertTrue(File(dir, "s1.trim").exists())
    }

    @Test fun `the tail falls back to end_wall minus idle_at when tail_ms is missing`() {
        assertEquals(60_000L, CallWatchTrim.cutPoint(mapOf("end_cause" to "idle", "end_wall" to "100000", "idle_at" to "64000"), 94_000))
    }

    @Test fun `backstop, cap, unreadable and new-edge ends are never cut`() {
        listOf("backstop", "max_len", "cap_unreadable", "backstop_unreadable", "new_edge", "app_stop").forEach { cause ->
            val dir = call(95_000)
            assertEquals(cause, Outcome.NOT_ELIGIBLE, CallWatchTrim.apply(dir, "s1", idle + ("end_cause" to cause), Media()) { failures += it })
            assertEquals(95_000L, File(dir, "s1.audio").length())
        }
    }

    @Test fun `a tail outside 5 to 60 s, or a cut that would leave under 1 s, is not cut`() {
        assertNull(CallWatchTrim.cutPoint(idle + ("tail_ms" to "4999"), 95_000))
        assertNull(CallWatchTrim.cutPoint(idle + ("tail_ms" to "60001"), 95_000))
        assertNull(CallWatchTrim.cutPoint(idle, 33_500))
        assertEquals(1_000L, CallWatchTrim.cutPoint(idle, 34_000))
    }

    @Test fun `a cut that fails publishes the recording untrimmed and says why`() {
        val dir = call(95_000)
        assertEquals(Outcome.FAILED, CallWatchTrim.apply(dir, "s1", idle, Media(failCut = true)) { failures += it })
        assertEquals(95_000L, File(dir, "s1.audio").length())
        assertFalse(File(dir, "s1.trim").exists())
        assertEquals(java.io.IOException::class.java, failures.single().javaClass)
    }

    @Test fun `a cut whose length is off is thrown away, the recording stays whole`() {
        val dir = call(95_000)
        assertEquals(Outcome.FAILED, CallWatchTrim.apply(dir, "s1", idle, Media(cutOff = 5_000)) { failures += it })
        assertEquals(95_000L, File(dir, "s1.audio").length())
        assertFalse(File(dir, "s1.cut").exists())
    }

    @Test fun `an unreadable length is a failure, never a guess`() {
        val dir = call(95_000)
        val media = object : CallWatchTrim.Media {
            override fun durationMs(file: File): Long? = null
            override fun cut(src: File, endMs: Long, out: File) = error("never")
        }
        assertEquals(Outcome.FAILED, CallWatchTrim.apply(dir, "s1", idle, media) { failures += it })
        assertEquals(95_000L, File(dir, "s1.audio").length())
    }

    @Test fun `a second pass never cuts again, even after a crash between the marker and the swap`() {
        val dir = call(95_000)
        val media = Media()
        assertEquals(Outcome.TRIMMED, CallWatchTrim.apply(dir, "s1", idle, media) { failures += it })
        assertEquals(Outcome.ALREADY, CallWatchTrim.apply(dir, "s1", idle, media) { failures += it })
        assertEquals(1, media.cuts)
        assertEquals(62_000L, File(dir, "s1.audio").length())
        // Crash case: the marker was written, the swap never ran; the next pass publishes the whole file.
        val crashed = call(95_000)
        File(crashed, "s1.trim").writeText("1700000000000")
        assertEquals(Outcome.ALREADY, CallWatchTrim.apply(crashed, "s1", idle, media) { failures += it })
        assertEquals(95_000L, File(crashed, "s1.audio").length())
    }

    @Test fun `a marker left by another call under the same stem does not stop this call's trim`() {
        val dir = call(95_000)
        File(dir, "s1.trim").writeText("1600000000000")
        assertEquals(Outcome.TRIMMED, CallWatchTrim.apply(dir, "s1", idle, Media()) { failures += it })
    }
}
