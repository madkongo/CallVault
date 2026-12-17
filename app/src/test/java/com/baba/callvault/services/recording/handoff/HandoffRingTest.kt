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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffRingTest {
    @Test fun compactAndPaddedRings() {
        val src = listOf(File("src"), File("app/src")).first { File(it, "test/cpp/wrap_test.cpp").isFile }
        val out = File.createTempFile("wrap_test", ".bin")
        fun run(vararg args: String) {
            val process = ProcessBuilder(*args).inheritIO().start()
            try {
                assertTrue(process.waitFor(90, TimeUnit.SECONDS))
                assertEquals(args.joinToString(), 0, process.exitValue())
            } finally {
                process.destroyForcibly()
            }
        }
        try {
            run("c++", "-std=c++17", "-o", out.path, File(src, "test/cpp/wrap_test.cpp").absolutePath)
            run(out.path, "33024", "256", "8192", "232", "6", "232", "0")
            fun check(size: Int, header: Int, frames: Int, reported: Int) {
                val g = HandoffGeometry(reported, 48000, 2, size)
                assertEquals(frames, g.wrapFrames)
                assertEquals(232, g.dataOff)
                run(out.path, "$size", "$header", "$frames", g.dataOff.toString(), "0", g.trialOffset.toString(), "0")
                if (header == 256) {
                    run(out.path, "$size", "$header", "$frames", g.dataOff.toString(), "0", g.trialOffset.toString(), "1")
                }
            }
            check(33024, 232, 8192, 8192) // Same mapping size, aligned tail instead of an extended header.
            check(33024, 256, 8192, 8192)
            check(20480, 232, 4096, 8192)
            check(16616, 232, 4096, 3840)
            check(16617, 232, 4096, 3840)
        } finally {
            out.delete()
        }
    }
}
