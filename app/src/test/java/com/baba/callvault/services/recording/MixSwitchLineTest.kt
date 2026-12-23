/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.scrcpy.ScrcpyLauncher
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.TestDropReason
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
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
import java.io.File

/** BabApps #701 point 7: the mid-call switch to the app-call capture leaves one line on EVERY way out, through the real service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MixSwitchLineTest {

    private val app: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        RecorderConnection.forceClear(TestDropReason.R)
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
        mockkObject(RecorderBackend); every { RecorderBackend.ensureRunning(any(), any(), any()) } returns false
        mockkObject(AdbShell); every { AdbShell.ensureConnected(any()) } returns false
        mockkObject(ScrcpyLauncher.Companion); every { ScrcpyLauncher.start(any(), any(), any(), any()) } throws IllegalStateException("no scrcpy in this test")
    }

    @After
    fun tearDown() {
        unmockkAll()
        RecorderConnection.forceClear(TestDropReason.R)
        AlwaysOnWriter.resetForTest()
    }

    private lateinit var service: RecordingForegroundService

    /** One switch of a call whose capture began [msAgo] ago; [engine] null: no recording is up. Returns its one line. */
    private fun switch(engine: AudioRecordingEngine?, msAgo: Long = 1_000L): String {
        File(app.filesDir, "call_decisions.txt").delete()
        service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        service.setCaptureStartedAtForTest(android.os.SystemClock.elapsedRealtime() - msAgo)
        val cls = RecordingForegroundService::class.java
        if (engine != null) {
            cls.getDeclaredField("currentState").apply { isAccessible = true }
                .set(service, RecordingServiceState.Active(engine, false, RecordingMetadata("+15555550123", RecordingDirection.INCOMING)))
        }
        cls.getDeclaredMethod("switchToAppCallMix", WifiCallRoute.Reason::class.java).apply { isAccessible = true }.invoke(service, WifiCallRoute.Reason.WIFI_CALL)
        val said = CallDecisionJournal.readForReport(app).orEmpty().lines().filter { "app-call mix switch:" in it }
        assertEquals("$said", 1, said.size)
        return said.single().substringAfter("app-call mix switch: ")
    }

    private fun engine(released: () -> Boolean) = mockk<AudioRecordingEngine>(relaxed = true).also {
        every { it.handoffRecording } returns true
        every { it.currentStartedAt } returns null
        every { it.release(any()) } answers { released() }
    }

    @Test
    fun `a call that is ending and a switch past the window say so and touch nothing`() {
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_COMMUNICATION
        val ending = switch(null)
        assertTrue(ending, ending.startsWith("from=NOT_REACHED reason=WIFI_CALL exit=CALL_ENDING"))
        val late = switch(engine { error("not reached") }, msAgo = 60_000L)
        assertTrue(late, late.startsWith("from=NOT_REACHED reason=WIFI_CALL exit=PAST_WINDOW"))
    }

    @Test
    fun `a first capture that did not stop is kept, and that is said`() {
        val line = switch(engine { false })
        assertTrue(line, line.startsWith("from=HANDOFF reason=WIFI_CALL exit=FIRST_CAPTURE_KEPT discarded=0ms mix=false carrier=false"))
    }

    @Test
    fun `a switch after which nothing records names what failed`() {
        val line = switch(engine { true })
        assertTrue(line, line.startsWith("from=HANDOFF reason=WIFI_CALL exit=NOTHING_STARTED"))
        assertTrue(line, "mix=false carrier=false" in line && !line.endsWith("failure=NONE"))
        assertTrue("the switch's own end is no hang-up: $line", "callending=false" in line)
    }

    @Test
    fun `a switch that threw names the class and never the message`() {
        val line = switch(engine { throw IllegalStateException("Dana Cohen") })
        assertTrue(line, line.startsWith("from=HANDOFF reason=WIFI_CALL exit=THREW") && "failure=IllegalStateException" in line && "Dana" !in line)
        assertTrue("nobody knows what was thrown away: $line", "discarded=UNKNOWNms" in line)
    }

    @Test
    fun `701 a hang-up during a switch after which nothing records is told as the call ending`() {
        val hangUp = RecordingForegroundService::class.java.getDeclaredField("stopDuringSwitch").apply { isAccessible = true }
        val line = switch(engine { hangUp.set(service, true); true })
        assertTrue(line, "exit=NOTHING_STARTED" in line && "callending=true" in line)
    }

    /** The replacement engines the switch builds: one for [works] starts, every other route fails. */
    private fun replacementsStartOnly(works: WifiCallRoute.Route) {
        mockkConstructor(AudioRecordingEngine::class)
        every { anyConstructed<AudioRecordingEngine>().startPipeline(any(), any(), any(), any(), any(), any()) } answers {
            val route = arg<WifiCallRoute.Route>(3)
            if (route != works) throw IllegalStateException("not this one")
            route
        }
        every { anyConstructed<AudioRecordingEngine>().isAppCallMix } returns (works == WifiCallRoute.Route.APP_CALL_MIX)
        every { anyConstructed<AudioRecordingEngine>().release(any()) } returns true
    }

    @Test
    fun `701 a switch that worked says the mix started`() {
        replacementsStartOnly(WifiCallRoute.Route.APP_CALL_MIX)
        val line = switch(engine { true })
        assertTrue(line, "exit=MIX_STARTED" in line && "mix=true carrier=false callending=false failure=NONE" in line)
    }

    @Test
    fun `701 a switch that went back to the carrier capture says so, and what failed`() {
        replacementsStartOnly(WifiCallRoute.Route.CALL_SOURCE)
        val line = switch(engine { true })
        assertTrue(line, "exit=CARRIER_RESTARTED" in line && "mix=false carrier=true callending=false failure=IllegalStateException" in line)
    }
}
