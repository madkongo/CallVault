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
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderCrashLog
import com.baba.callvault.server.RecorderDiagnostics
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** BabApps #701 point 4: at a fresh recorder the app tells the crash an earlier one kept, once, never while a call is up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderLeftoversTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L
    private var crash = ""

    @Before
    fun setUp() {
        RecorderDiagnostics.forgetTrustForTest()
        RecorderCrashLog.forgetForTest()
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
    }

    @After
    fun tearDown() {
        RecorderDiagnostics.forgetTrustForTest()
        RecorderCrashLog.forgetForTest()
        AlwaysOnWriter.resetForTest()
    }

    private val service: IRecorderService by lazy {
        val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
        mockk(relaxed = true) {
            every { asBinder() } returns binder
            every { hostApkPath() } returns app.applicationInfo.sourceDir
            every { diagnosticDump(RecorderCrashLog.DUMP_KEY, any()) } answers { crash }
        }
    }

    private fun read(callUp: () -> Boolean = { false }) =
        RecorderLeftovers.read(app, service, callUp) { now }

    private fun lines(text: String) = CallDecisionJournal.readForReport(app).orEmpty().lines().filter { text in it }

    private fun crashed(t: Throwable): String {
        RecorderCrashLog.forgetForTest()
        val file = File(tmp.newFolder(), "crash")
        assertTrue(RecorderCrashLog.record(t, "", 41, file))
        return RecorderCrashLog.dump(file)
    }

    @Test
    fun `a crash after the start is told once, marked as after the start, with its class and never its message`() {
        crash = crashed(IllegalStateException("in the call with Dana Cohen"))
        read(); read()
        val said = lines("recorder: an exception nobody caught AFTER it had started")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), "(not a start-up failure): IllegalStateException" in said.single())
        assertFalse(said.single(), "Dana" in said.single())
        Thread.sleep(5) // the record is known by its time in ms
        crash = crashed(SecurityException("x"))
        read()
        assertEquals("another crash is another line", 2, lines("recorder: an exception nobody caught AFTER").size)
    }

    @Test
    fun `nothing is asked of the recorder while a call is up, and the next fresh recorder is asked`() {
        crash = crashed(IllegalStateException("x"))
        read(callUp = { true })
        verify(exactly = 0) { service.diagnosticDump(any(), any()) }
        read()
        assertEquals(1, lines("recorder: an exception nobody caught AFTER").size)
    }
}
