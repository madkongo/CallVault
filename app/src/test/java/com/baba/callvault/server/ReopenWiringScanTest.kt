/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wiring the reopen depends on (BabApps #569), pinned by reading the source because the classes involved cannot be built in a JVM test:
 * - #327 (C180): the microphone is started AFTER the encoder is set up, and a reopen never touches the encoder.
 * - the recorder's stop calls [RecordingSession.markEnding] right after it claimed the capture and before the posted stop runs.
 * Each sample below is a line that must trip the scan, so the scan cannot pass by finding nothing.
 */
class ReopenWiringScanTest {

    private fun src(rel: String): String =
        listOf(File("src/main/java/com/baba/callvault/$rel"), File("app/src/main/java/com/baba/callvault/$rel")).first { it.isFile }.readText()

    private val encoderWords = Regex("""EncoderOpener|MediaCodec|MediaMuxer|openEncoder|EncoderPump""")

    @Test
    fun `a reopen never calls the encoder opener, the codec or the muxer`() {
        val loop = src("server/DirectReadLoop.kt")
        val code = loop.lineSequence().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }.joinToString("\n")
        assertEquals("the reader loop has no encoder in it", emptyList<String>(), encoderWords.findAll(code).map { it.value }.toList())
        assertTrue("sample: the scan trips on an encoder call", encoderWords.containsMatchIn("val enc = EncoderOpener.open(mime)"))
    }

    @Test
    fun `the microphone starts after the encoder is set up (327)`() {
        val s = src("server/DirectAudioRecorderSession.kt")
        val encoder = s.indexOf("openEncoder(mime, encodeChannels)")
        val mic = s.indexOf("opener.start(opened.port)")
        assertTrue("encoder at $encoder, mic start at $mic", encoder in 0 until mic)
        assertTrue(s.indexOf("MediaMuxer(outFd.fileDescriptor") in encoder until mic)
    }

    @Test
    fun `the recorder's stop marks the session ending right after it claims the capture and before the posted stop`() {
        val s = src("server/RecorderServiceImpl.kt")
        val from = s.indexOf("override fun stopForWatch()")
        val cas = s.indexOf("recordingActive.compareAndSet(true, false)", from)
        val mark = s.indexOf("session?.markEnding()", from)
        val post = s.indexOf("postJob {", from)
        assertTrue("claim at $cas, markEnding at $mark, postJob at $post", cas in 0 until mark && mark < post)
        assertTrue("sample: a stop without the mark does not satisfy the scan", "recordingActive.compareAndSet(true, false)\npostJob {".indexOf("markEnding") < 0)
    }

    @Test
    fun `the loop is built with both stop flags`() {
        val s = src("server/DirectAudioRecorderSession.kt")
        assertTrue(s.contains("stopped = { stopRequested.get() || ending.get() }"))
    }

    @Test
    fun `T34 the reader never reads the audio mode or calls Telecom, the encoder never sees the watch, and the session builds the watch before its threads`() {
        val forbidden = Regex("""SystemAudioReader|\.mode\(\)|\bgetMode\b|isInManagedCall|ManagedCallWitness""")
        val loop = src("server/DirectReadLoop.kt")
        assertEquals("the reader loop names no mode source and no witness", emptyList<String>(), forbidden.findAll(loop).map { it.value }.toList())
        assertTrue("sample: the scan trips on a mode read", forbidden.containsMatchIn("val m = SystemAudioReader().mode()"))
        val encoder = src("server/DirectEncodeLoop.kt")
        assertEquals("the encoder loop takes no mode or watch", emptyList<String>(), Regex("""\bModeWatch\b|\bDirectModeWatch\b|\bmodeWatch\b|ModeCache|sideTick|\bmodeReader\b""").findAll(encoder).map { it.value }.toList())
        val s = src("server/DirectAudioRecorderSession.kt")
        assertTrue(s.contains("DirectFaultHooks.opener(opener, faults), modeWatch, readerTime,"))
        assertTrue("the encoder gets the stop flag", s.contains("stopping = { stopRequested.get() || ending.get() }"))
        assertTrue("the watch starts before the threads", s.indexOf("modeWatch.start()") in 0 until s.indexOf("encodeThread = Thread"))
        assertTrue("the only call of the system's mode is inside the watch's read", s.lines().count { it.contains("modeSource.modeRead()") } == 1)
    }

    @Test
    fun `the takeover feed hands the parts of an overrun gap to the stream`() {
        val s = src("server/TakeoverFeed.kt")
        assertTrue(s.contains("emit(driver.gap(lost))"))
        assertTrue("sample: a bare gap call (which drops the parts) is what the scan must catch", Regex("""driver\.gap\(lost\)\s+else""").containsMatchIn("if (driver != null) driver.gap(lost) else events.add("))
        assertEquals(0, Regex("""driver\.gap\(lost\)\s+else""").findAll(s).count())
    }

    @Test
    fun `a gap filled on the same record rebaselines the ring ledger`() {
        val s = src("server/DirectReadLoop.kt")
        val body = s.substring(s.indexOf("private fun endRunOnSameRecord"), s.indexOf("private fun onNoAudio"))
        assertTrue(body.contains("ledger.rebaseline()"))
        assertTrue("sample: a body without it must fail the scan", !"val verdict = observeMode(now)".contains("ledger.rebaseline()"))
    }
}
