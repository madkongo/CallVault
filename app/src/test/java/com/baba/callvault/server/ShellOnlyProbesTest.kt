/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * W3-G15 §4 (N2-160, N2-161), through the real recorder class: the two shell-only probes no longer touch a call.
 * `startHandoffHeld` keeps its AIDL slot and refuses; `captureSelfTest` refuses unless the recorder knows it is idle.
 */
class ShellOnlyProbesTest {

    @Before
    fun setUp() = CaptureSelfTestGate.forgetForTest()

    @After
    fun tearDown() = CaptureSelfTestGate.forgetForTest()

    private fun recorder() = RecorderServiceImpl("/nonexistent.apk")

    @Test
    fun `startHandoffHeld refuses and leaves the held speaker turns alone`() {
        val impl = recorder()
        val hold = RecorderServiceImpl::class.java.getDeclaredField("speakerTurnsHold").apply { isAccessible = true }.get(impl) as SpeakerTurnsHold
        hold.store("turns of the last call")

        val answer = impl.startHandoffHeld("voice-call", 48_000, 1)

        assertFalse(answer)
        assertEquals("turns of the last call", impl.speakerTurns())
    }

    @Test
    fun `the self-test refuses without arming anything when the audio mode cannot be read`() {
        // A JVM has no audio service: the mode is unknown, and an unknown is a refusal (a call may be up).
        val answer = recorder().captureSelfTest()

        assertTrue(answer, answer.startsWith("refused"))
        assertFalse(VoipAudioPolicy.isArmed)
    }
}
