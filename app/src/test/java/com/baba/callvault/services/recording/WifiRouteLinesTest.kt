/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.integrations.scrcpy.ScrcpyLauncher
import com.baba.callvault.server.RecorderBackend
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

/** BabApps #695 r4 B5: a report says what the route check read, at the call's start and on `cv-route`, through the real service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WifiRouteLinesTest {
    private val app: Context = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        ShadowBuild.setManufacturer("samsung")
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(app).setVoipRecordingEnabled(false)
        AppPreferences(app).setWifiBothSidesEnabled(true)
        mockkObject(VoipTelephonyGate)
        every { VoipTelephonyGate.managedCallInProgress(any()) } returns true
        every { VoipTelephonyGate.managedCallOrNull(any()) } returns true
        // No recorder and no phone in this test: the start fails after the route check, which is all it needs.
        mockkObject(RecorderBackend); every { RecorderBackend.ensureRunning(any(), any(), any()) } returns false
        mockkObject(AdbShell); every { AdbShell.ensureConnected(any()) } returns false
        mockkObject(ScrcpyLauncher.Companion); every { ScrcpyLauncher.start(any(), any(), any(), any()) } throws IllegalStateException("no scrcpy in this test")
    }

    @After fun tearDown() { unmockkAll() }

    private fun lines(prefix: String) = UsbDebuggingEvents.readForReport(app).orEmpty().lines().filter { prefix in it }

    @Test fun `695 r4 a call that starts in IN CALL leaves one line with what the start check read and decided`() {
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_CALL
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        service.onStartCommand(
            Intent(app, RecordingForegroundService::class.java).apply {
                action = RecordingForegroundService.ACTION_START_RECORDING
                putExtra(RecordingMetadata.EXTRA_METADATA, RecordingMetadata("+15555550123", RecordingDirection.INCOMING))
            }, 0, 1,
        )
        val deadline = System.nanoTime() + 20_000_000_000L
        while (lines("wifi route at start:").isEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        val said = lines("wifi route at start:")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), "wifi route at start: CALL_SOURCE reason=MODE_NOT_IN_COMMUNICATION mode=IN_CALL incallfirst=true players=0 appcalls=false bothsides=true" in said.single())
    }

    @Test fun `695 r4 the route line on cv-route carries what led to its reason`() {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_IN_CALL
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        service.routeDecisionForTest()
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        service.setCaptureStartedAtForTest(android.os.SystemClock.elapsedRealtime() - 1_000)
        mockkObject(com.baba.callvault.server.RecorderConnection)
        every { com.baba.callvault.server.RecorderConnection.isConnected } returns true
        val active = RecordingServiceState.Active(mockk<AudioRecordingEngine>(relaxed = true).also { every { it.isLocalFallback } returns false }, false, mockk(relaxed = true))
        service.shippedRouteStep(active, lastRead = { null }, wifiProven = { false })
        val said = lines("wifi route:")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), "wifi route: CALL_SOURCE reason=APP_CALLS_OFF mode=IN_COMMUNICATION incallfirst=true players=0 appcalls=false bothsides=true" in said.single())
    }
}
