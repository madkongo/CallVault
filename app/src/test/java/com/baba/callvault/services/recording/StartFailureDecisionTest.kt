/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.scrcpy.ScrcpyLauncher
import com.baba.callvault.server.CallStartSerials
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.TestDropReason
import com.baba.callvault.services.call.CallSessionManager
import com.baba.callvault.services.call.RecordingServiceCommander
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import io.mockk.every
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

/** BabApps #701 point 1: every way a call's start fails for good is in the DECISIONS file, which outlives a day of recorder churn, with the start's own facts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StartFailureDecisionTest {

    private val app: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        RecorderConnection.forceClear(TestDropReason.R)
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(app).setVoipRecordingEnabled(false)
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

    private fun decisions(text: String) = CallDecisionJournal.readForReport(app).orEmpty().lines().filter { text in it }

    @Test
    fun `a start whose pipeline could not be built leaves its facts, once`() {
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        service.onStartCommand(
            Intent(app, RecordingForegroundService::class.java).apply {
                action = RecordingForegroundService.ACTION_START_RECORDING
                putExtra(RecordingMetadata.EXTRA_METADATA, RecordingMetadata("+15555550123", RecordingDirection.INCOMING))
            }, 0, 1,
        )
        val deadline = System.nanoTime() + 20_000_000_000L
        while (decisions("call start FAILED:").isEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        val said = decisions("call start FAILED:")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), "recorderConnected=false adbd=" in said.single())
    }

    /** The call reads [line] when the wait is entered and [later] from then on. */
    private fun wait(line: CarrierRecorderWait.Line, later: CarrierRecorderWait.Line = line): CarrierRecorderWait {
        var now = 0L
        var reads = 0
        return CarrierRecorderWait(
            budget = CallStartSerials().onAcceptedStart(0), line = { if (reads++ == 0) line else later }, newCallAnnounced = { false }, bringUp = { true }, connected = { false }, nudged = { false },
            gate = { null }, clock = { now }, sleep = { now += it }, log = {},
        )
    }

    private fun startWith(line: CarrierRecorderWait.Line, later: CarrierRecorderWait.Line = line) {
        val service: Service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        runCatching { AudioRecordingEngine().startPipeline(service, RecordingMetadata("+15555550123", RecordingDirection.INCOMING), { false }, carrierWait = wait(line, later)) }
    }

    @Test
    fun `a carrier wait that was not entered and a late start that was refused are decisions`() {
        startWith(CarrierRecorderWait.Line.IDLE)
        assertEquals(1, decisions("carrier wait: not entered").size)
        startWith(CarrierRecorderWait.Line.OFFHOOK)
        assertEquals(1, decisions("but the late start was refused").size)
    }

    private class Refusing(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun startForegroundService(service: Intent): ComponentName? = throw IllegalStateException("refused by the test")
    }

    @Test
    fun `a service start Android refused is a decision`() {
        RecordingServiceCommander(Refusing(app)).send(RecordingForegroundService.ACTION_START_RECORDING)
        assertEquals(1, decisions("service start refused for ").size)
    }

    @Test
    fun `giving up after the second refusal is a decision`() {
        val manager = CallSessionManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(app)
        val noteStartSent = CallSessionManager::class.java.declaredMethods.single { it.name == "noteStartSent" }.apply { isAccessible = true }
        repeat(2) { noteStartSent.invoke(manager, { false }, false) }
        assertEquals(1, decisions("no more re-sends for this call").size)
    }

    @Test
    fun `701 a carrier wait that ended with nothing recorded is a decision`() {
        startWith(CarrierRecorderWait.Line.OFFHOOK, later = CarrierRecorderWait.Line.IDLE)
        val said = decisions("carrier wait: ended with nothing recorded after")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), said.single().endsWith("attempts (the call is over)"))
    }
}
