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
import com.baba.callvault.server.CaptureRoute
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.RecorderDiagnostics
import com.baba.callvault.server.StreamEndFact
import com.baba.callvault.server.TestDropReason
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import com.baba.callvault.utils.safelog.SafeWire
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** BabApps #701 points 5 and 6: what stopped a capture from opening, and a stream that ended by itself, reach the call's decisions file at the engine's release. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CaptureEvidenceWiringTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var clock = 1_000L

    @Before
    fun setUp() {
        RecorderConnection.forceClear(TestDropReason.R)
        RecorderDiagnostics.forgetTrustForTest()
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "call_decisions.txt").delete()
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        RecorderDiagnostics.forgetTrustForTest()
        AlwaysOnWriter.resetForTest()
    }

    private fun decisions(text: String) = CallDecisionJournal.readForReport(app).orEmpty().lines().filter { text in it }

    /** Releases a daemon-mode engine whose recorder answers [answer]. */
    private fun releaseWith(answer: String) {
        val b: IBinder = mockk(relaxed = true) { every { pingBinder() } returns true; every { isBinderAlive } returns true }
        val recorder: IRecorderService = mockk(relaxed = true) {
            every { asBinder() } returns b
            every { isRecording() } returns false
            every { hostApkPath() } returns app.applicationInfo.sourceDir
            every { captureDiagnostics() } returns answer
        }
        RecorderConnection.onBinderReceived(recorder)
        AudioRecordingEngine().apply {
            setCaptureModesForTest(daemon = true, handoff = false)
            setAppContextForTest(app)
            rememberStartBinderForTest(b)
        }.release()
    }

    @Test
    fun `a recorder that opened no capture says what failed, last and first, never the message`() {
        releaseWith(CaptureRoute.notOpened("", IllegalStateException("no scrcpy for Dana Cohen"), SecurityException("denied for Dana Cohen")))
        val said = decisions("the recorder opened no capture for this call:")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), "IllegalStateException" in said.single() && "the direct capture had failed first: SecurityException" in said.single())
        assertFalse(said.single(), "Dana" in said.single())
    }

    @Test
    fun `without a failed direct capture the line names the one failure, and the refused route stays the first line`() {
        val answer = CaptureRoute.notOpened(CaptureRoute.scrcpyRefused(), java.io.IOException("x"), null)
        assertEquals(CaptureRoute.scrcpyRefused(), answer.lines().first())
        releaseWith(answer)
        val said = decisions("the recorder opened no capture for this call:")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), "IOException" in said.single() && "had failed first" !in said.single())
        assertEquals("nothing failed: the text is as before", "path=direct", CaptureRoute.notOpened("path=direct", null, null))
    }

    private fun fact() = StreamEndFact { clock }

    @Test
    fun `a recorder's stream that ended by itself is told with how and when`() {
        val fact = fact(); clock += 4_200
        fact.ended("broken pipe"); fact.stopping(); clock += 60_000; fact.ended(null)
        releaseWith(SafeWire.encode(fact.line()!!))
        val said = decisions("the capture's scrcpy stream ended before it was stopped:")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), said.single().endsWith("ERROR at=4200ms"))
    }

    @Test
    fun `the app's own stream that ended by itself is told too, and an ordinary stop says nothing`() {
        fun releaseLocal(fact: StreamEndFact) = AudioRecordingEngine().apply {
            setCaptureModesForTest(daemon = false, handoff = false)
            setAppContextForTest(app)
            localStreamEnd = fact
        }.release()
        releaseLocal(fact().also { it.stopping(); it.ended(null) })
        assertEquals(emptyList<String>(), decisions("scrcpy stream ended"))
        assertNull(fact().line())
        val early = fact(); clock += 900; early.ended(null)
        releaseLocal(early)
        val said = decisions("scrcpy stream ended")
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), said.single().endsWith("END_OF_STREAM at=900ms"))
    }
}
