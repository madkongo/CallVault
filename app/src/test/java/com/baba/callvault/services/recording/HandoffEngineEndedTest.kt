/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review C33, engine half: a resilient recording that ends early mid-call stops being reported as recording, and the
 * service is told at once, so it neither keeps saying "recording" nor counts the short file as Verified.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffEngineEndedTest {

    private fun liveEngine() = AudioRecordingEngine().apply {
        setCaptureModesForTest(daemon = false, handoff = true)
        setHandoffRecordingForTest(true)
    }

    @Test
    fun `an early end clears the recording flag and tells the service once with the line`() {
        val engine = liveEngine()
        val told = mutableListOf<String>()
        engine.onHandoffCaptureEnded = { told += it }

        engine.handoffCaptureEnded("handoff capture ended early: exit=stalled")
        engine.handoffCaptureEnded("a second word must not tell twice")

        assertFalse(engine.handoffRecording)
        assertEquals(listOf("handoff capture ended early: exit=stalled"), told)
    }

    @Test
    fun `an end after the engine stopped caring is not reported`() {
        val engine = AudioRecordingEngine().apply { setCaptureModesForTest(daemon = false, handoff = true) }
        val told = mutableListOf<String>()
        engine.onHandoffCaptureEnded = { told += it }

        engine.handoffCaptureEnded("late")

        assertTrue(told.isEmpty())
    }

    @Test
    fun `a service listener that throws cannot break the engine`() {
        val engine = liveEngine()
        engine.onHandoffCaptureEnded = { throw IllegalStateException("service gone") }

        engine.handoffCaptureEnded("x")

        assertFalse(engine.handoffRecording)
    }
}
