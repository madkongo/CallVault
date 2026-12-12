/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.CaptureLevelMeter
import com.baba.callvault.server.LiveCaptureZeroRun
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * G02-D3 r5 (BabApps #393, general review H2): the per-channel runs the Wi-Fi route reads must be published in EVERY capture path. HandoffEncoder's meter used to leave them out, so in handoff
 * mode the route saw RUNS_UNSUPPORTED before any probe and could never fire.
 */
class HandoffMeterRunsTest {
    @Before fun setUp() { LiveCaptureZeroRun.clear() }

    private fun stereo(ms: Int, farSound: Boolean): ByteArray {
        val frames = 16_000 * ms / 1000
        val b = ByteArray(frames * 4)
        for (f in 0 until frames) {
            b[f * 4] = 0x10; b[f * 4 + 1] = 0x0B // near: 2832
            if (farSound) { b[f * 4 + 2] = 0x20; b[f * 4 + 3] = 0x03 }
        }
        return b
    }

    @Test fun `a meter built the way every capture path builds it publishes each channel's own run, so the route reads the far run`() {
        val session = LiveCaptureZeroRun.begin()
        val meter = CaptureLevelMeter.forLiveRun(2, 16_000, session)
        val pcm = stereo(4_000, farSound = false)
        meter.accept(pcm, pcm.size)
        val six = LiveCaptureZeroRun.readSix(nearChannel = 0)
        assertEquals("near has sound: run 0", 0L, six[2])
        assertTrue("VOICE_CALL's far has been zero for about 4 s: ${six.toList()}", six[4] in 3_800L..4_000L)
        assertEquals("the selected far is the same channel in a plain capture", six[4], six[3])
    }

    @Test fun `a far channel that has sound has a zero run of zero`() {
        val session = LiveCaptureZeroRun.begin()
        val meter = CaptureLevelMeter.forLiveRun(2, 16_000, session)
        val pcm = stereo(2_000, farSound = true)
        meter.accept(pcm, pcm.size)
        assertEquals(0L, LiveCaptureZeroRun.readSix(0)[4])
    }

    @Test fun `both capture paths build their meter through the one wiring`() {
        val dir = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val base = "com/baba/callvault"
        for (f in listOf("services/recording/handoff/HandoffEncoder.kt", "server/DirectAudioRecorderSession.kt")) {
            val src = File(dir, "$base/$f").readText()
            assertTrue("$f builds its meter with CaptureLevelMeter.forLiveRun", src.contains("CaptureLevelMeter.forLiveRun("))
            assertTrue("$f does not build a meter with its own, shorter wiring", !Regex("""[^.]CaptureLevelMeter\(""").containsMatchIn(src))
        }
    }
}
