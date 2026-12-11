/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Service
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.scrcpy.ScrcpyLauncher
import com.baba.callvault.server.CallStartSerials
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G06-B2 r2, general M5: the carrier wait through the REAL engine. It is entered only where today throws (every path and the local
 * fallback failed), never when the fallback connects, never without a wait (a mid-call route switch passes none), and a recovered
 * wait runs the capture paths again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LateStartWiringTest {

    private lateinit var service: Service
    private val meta = RecordingMetadata("+15555550123", RecordingDirection.INCOMING)
    private var lineReads = 0
    private var bringUps = 0

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        mockkObject(RecorderBackend)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns false
        mockkObject(AdbShell)
        every { AdbShell.ensureConnected(any()) } returns false
        mockkObject(ScrcpyLauncher.Companion)
        every { ScrcpyLauncher.start(any(), any(), any(), any()) } throws IllegalStateException("no scrcpy in this test")
    }

    @After
    fun tearDown() {
        unmockkAll()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    private fun wait(line: CarrierRecorderWait.Line): CarrierRecorderWait {
        var now = 0L
        val budget = CallStartSerials().onAcceptedStart(0)
        return CarrierRecorderWait(
            budget = budget,
            line = { lineReads++; line },
            newCallAnnounced = { false },
            bringUp = { bringUps++; true },
            connected = { false },
            nudged = { false },
            gate = { null },
            clock = { now },
            sleep = { now += it },
            log = {},
        )
    }

    private fun start(w: CarrierRecorderWait?): Throwable? =
        runCatching { AudioRecordingEngine().startPipeline(service, meta, { false }, carrierWait = w) }.exceptionOrNull()

    @Test
    fun `every path and the fallback failed - the wait is entered (the call-state read), and an idle line ends as today`() {
        val e = start(wait(CarrierRecorderWait.Line.IDLE))
        assertTrue(e is PipelineInitializationException)
        assertEquals("the wait read the call state once, to decide entry", 1, lineReads)
        // General M4: every call-path bring-up says which row it took, always on.
        val log = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(service).orEmpty()
        assertTrue(log, log.contains("call bring-up: daemon NOT_UP in"))
    }

    @Test
    fun `the local fallback connects - the wait is never entered`() {
        every { AdbShell.ensureConnected(any()) } returns true
        val e = start(wait(CarrierRecorderWait.Line.OFFHOOK))
        assertTrue(e is PipelineInitializationException)
        assertEquals(0, lineReads)
    }

    @Test
    fun `no wait passed (a mid-call route switch) - today's error, nothing waits`() {
        val e = start(null)
        assertTrue(e is PipelineInitializationException)
        assertFalse(e!!.message.orEmpty().contains("wait"))
    }

    @Test
    fun `a recovered wait runs the capture paths again, and a refused late start is today's error with its reason`() {
        val e = start(wait(CarrierRecorderWait.Line.OFFHOOK))
        assertTrue(bringUps >= 1)
        assertTrue(e is PipelineInitializationException)
        assertTrue(e!!.message, e.message.orEmpty().contains("the late start was refused"))
    }
}
