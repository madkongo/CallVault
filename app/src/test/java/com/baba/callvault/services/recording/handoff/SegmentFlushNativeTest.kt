/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * G02-D3 r5 (Kotlin review H1): the native frame boundary of a SEGMENT_END, tested at the native level. `segment_flush.h` is the very header `audiohandoff.cpp` includes; this test builds
 * `src/test/cpp/segment_flush_test.cpp` with the host's C++ compiler and runs it over real pipes (a full pipe, a reader that frees room, a reader that is gone). Skipped, with its reason, on a
 * machine with no C++ compiler.
 */
class SegmentFlushNativeTest {
    private fun root(): File = listOf(File("src"), File("app/src")).first { File(it, "test/cpp/segment_flush_test.cpp").isFile }

    private fun compiler(): String? = listOf("c++", "clang++", "g++").firstOrNull { cc ->
        runCatching { ProcessBuilder(cc, "--version").redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor() == 0 }.getOrDefault(false)
    }

    @Test fun `half a frame left by an abandoned segment-end flush is completed, or the pipe is closed, and the next writer always starts on a frame boundary`() {
        val cc = compiler()
        assumeTrue("no host C++ compiler, the native frame-boundary test cannot run here", cc != null)
        val src = root()
        val out = File.createTempFile("segment_flush_test", ".bin").also { it.deleteOnExit() }
        val build = ProcessBuilder(cc, "-std=c++17", "-pthread", "-o", out.absolutePath, File(src, "test/cpp/segment_flush_test.cpp").absolutePath).redirectErrorStream(true).start()
        val buildLog = build.inputStream.bufferedReader().readText()
        assertTrue("the native test builds: $buildLog", build.waitFor(120, TimeUnit.SECONDS) && build.exitValue() == 0)
        val run = ProcessBuilder(out.absolutePath).redirectErrorStream(true).start()
        val log = run.inputStream.bufferedReader().readText()
        assertTrue("the native test finishes", run.waitFor(60, TimeUnit.SECONDS))
        assertEquals("native test output: $log", 0, run.exitValue())
        assertTrue(log, log.contains("ALL OK"))
    }

    @Test fun `native drain calls it for a segment end, closes the pipe when it cannot be completed and says so with its own exit`() {
        val native = File(src(), "main/cpp/audiohandoff.cpp").readText()
        assertTrue(native.contains("exitReason == DRAIN_EXIT_SEGMENT_END && !completeFrame("))
        assertTrue(native.contains("exitReason = DRAIN_EXIT_SEGMENT_CLOSED"))
        assertTrue("no double close: the later close is skipped once this one ran", native.contains("!fdClosedHere && exitReason != DRAIN_EXIT_SEGMENT_END"))
        assertEquals(AudioHandoffNative.DrainExit.SEGMENT_CLOSED, AudioHandoffNative.DrainExit.of(8))
        assertTrue("it is not a clean stop: nothing treats it as the end of the call", !AudioHandoffNative.DrainExit.SEGMENT_CLOSED.isClean)
    }

    private fun src() = root()
}
