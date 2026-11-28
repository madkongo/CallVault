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
        RecorderConnection.forceClear("test setup")
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear("test teardown")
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

    @Test
    fun `a direct failure names the class only`() {
        val line = routeLineFor(CaptureRoute.scrcpyAfterDirectFailure(IllegalStateException("AudioRecord for Sara Cohen")))
        assertTrue(line, line.endsWith("actual=scrcpy (direct failed: IllegalStateException) (from the recorder's own line)"))
        assertFalse(line.contains("Sara"))
    }
}
