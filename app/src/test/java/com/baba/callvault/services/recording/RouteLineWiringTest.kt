/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.CaptureRoute
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-A1 (#278, design §2.3, §9 RouteLineWiringTest): the real [AudioRecordingEngine.release] writes one always-on
 * `capture route:` line, asked vs actual, from a fake recorder binder answering each shape; the recorder's exception text never
 * reaches it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RouteLineWiringTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AlwaysOnWriter.resetForTest()
    }

    private fun binder(): IBinder = mockk(relaxed = true) {
        every { pingBinder() } returns true
        every { isBinderAlive } returns true
    }

    /** Releases a daemon-mode engine whose recorder answers [answer] (null: the call throws), and returns its route line. */
    private fun routeLineFor(answer: String?): String {
        File(app.filesDir, "usb_debugging_events.txt").delete()
        val b = binder()
        val recorder: IRecorderService = mockk(relaxed = true) {
            every { asBinder() } returns b
            every { isRecording() } returns false
            if (answer == null) every { captureDiagnostics() } throws android.os.RemoteException("gone")
            else every { captureDiagnostics() } returns answer
        }
        RecorderConnection.onBinderReceived(recorder)
        AudioRecordingEngine().apply {
            setCaptureModesForTest(daemon = true, handoff = false)
            setAppContextForTest(app)
            rememberStartBinderForTest(b)
        }.release()
        val lines = UsbDebuggingEvents.readForReport(app).orEmpty().lines().filter { it.contains("capture route:") }
        assertEquals(lines.toString(), 1, lines.size)
        return lines.single()
    }

    @Test
    fun `each recorder answer gives its actual route`() {
        val asked = "capture route: asked=daemon scrcpy (muxer) actual="
        assertTrue(routeLineFor(CaptureRoute.direct()).endsWith("${asked}direct (from the recorder's own line)"))
        assertTrue(routeLineFor(CaptureRoute.scrcpyDirectUnsupported()).endsWith("${asked}scrcpy (direct not supported) (from the recorder's own line)"))
        assertTrue(routeLineFor("").endsWith("${asked}not reported (older recorder or app-call mix) (from the recorder's own line)"))
        assertTrue(routeLineFor(null).endsWith("${asked}unknown (no answer) (from the recorder's own line)"))
    }

    private fun routeLinesOf(engine: AudioRecordingEngine): List<String> {
        engine.release()
        return UsbDebuggingEvents.readForReport(app).orEmpty().lines().filter { it.contains("capture route:") }
    }

    @Test
    fun `the handoff path says its route (round 2 L1)`() {
        val lines = routeLinesOf(AudioRecordingEngine().apply {
            setCaptureModesForTest(daemon = false, handoff = true)
            setAppContextForTest(app)
        })
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().endsWith("capture route: asked=handoff (resilient) actual=handoff (the app's own capture; no recorder path line)"))
    }

    @Test
    fun `the local scrcpy path says it has no recorder`() {
        val lines = routeLinesOf(AudioRecordingEngine().apply {
            setCaptureModesForTest(daemon = false, handoff = false)
            setAppContextForTest(app)
        })
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().endsWith("capture route: asked=local scrcpy over ADB (muxer) actual=local scrcpy (no recorder)"))
    }

    @Test
    fun `the app-call end writes its route from the recorder's answer, right after reading it (round 2 L1)`() {
        // The coordinator's end needs a live app-call episode; the line is pinned in its body instead, after the one read it uses.
        val body = com.baba.callvault.system.storage.G16dSource.body("services/recording/VoipRecordingCoordinator.kt", "private fun endRecording(")
        val read = body.indexOf("RecorderDiagnostics.read(")
        val line = body.indexOf("VoipLines.CO_ROUTE, RouteRead.arg(diagnostics)")
        assertTrue("the read", read >= 0)
        assertTrue("the route line, after the read", line > read)
        assertEquals("not reported (older recorder or app-call mix)", RouteRead.of(""))
    }

    @Test
    fun `the root scrcpy refusal is told in the route line, from the failed start's answer (W3-G13 4_2)`() {
        // What the recorder answers after a failed start whose route was refused: the route line beside the FAILED finish line.
        val answer = CaptureRoute.scrcpyRefused() + "\n" + com.baba.callvault.server.encoder.FinishLine.line(7, com.baba.callvault.server.encoder.FinishLine.State.FAILED, null, null)
        val line = routeLineFor(answer)
        assertTrue(line, line.endsWith("actual=scrcpy refused (no root-only folder for the root recorder) (from the recorder's own line)"))
    }

    @Test
    fun `a direct failure names the class only`() {
        val line = routeLineFor(CaptureRoute.scrcpyAfterDirectFailure(IllegalStateException("AudioRecord for Sara Cohen")))
        assertTrue(line, line.endsWith("actual=scrcpy (direct failed: IllegalStateException) (from the recorder's own line)"))
        assertFalse(line.contains("Sara"))
    }
}
