/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.system.storage.G16dSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** BabApps #701 points 4, 5 and 6 on the recorder's side: the real hosts and session keep the reason and answer it over the methods the app already calls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderEvidenceHostTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var before: Thread.UncaughtExceptionHandler? = null

    @Before
    fun setUp() {
        RecorderStartupLog.forgetForTest()
        before = Thread.getDefaultUncaughtExceptionHandler()
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(before)
        RecorderStartupLog.forgetForTest()
        AppStartBinderSender.resetForTest()
    }

    private fun pfd() = ParcelFileDescriptor.open(tmp.newFile(), ParcelFileDescriptor.MODE_READ_WRITE)

    private fun read(answer: String) = RecorderDiagnostics.plainOf(answer, trusted = true).lines.map { it.render() }

    @Test
    fun `a start whose capture never opened answers what failed beside its finish line`() {
        val service = RecorderServiceImpl("/nowhere.apk")
        service.startRecording(ScrcpyAudioSource.entries.first().cliKey, ScrcpyAudioCodec.entries.first().cliKey, 64_000, pfd())
        val deadline = System.nanoTime() + 20_000_000_000L
        while ("FAILED" !in service.captureDiagnostics().orEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
        val answer = service.captureDiagnostics().orEmpty()
        val said = read(answer).filter { it.startsWith("the recorder opened no capture for this call:") }
        assertEquals(answer, 1, said.size)
        assertTrue(said.single(), "IOException" in said.single())
        assertFalse("never the message", "stale" in answer)
    }

    private fun session() = RecorderSession(ScrcpyAudioSource.entries.first(), ScrcpyAudioCodec.entries.first(), 64_000, pfd(), "/nowhere.jar", finishId = 9L)
    private fun streamEnd(s: RecorderSession) = RecorderSession::class.java.getDeclaredField("streamEnd").apply { isAccessible = true }.get(s) as StreamEndFact

    @Test
    fun `the scrcpy session answers a stream that ended by itself, and nothing for one that ended after its stop`() {
        val early = session()
        assertEquals("a running session answers as before", emptyList<String>(), read(early.captureDiagnostics()))
        streamEnd(early).ended(null)
        assertTrue(early.captureDiagnostics(), read(early.captureDiagnostics()).single().startsWith("the capture's scrcpy stream ended before it was stopped: END_OF_STREAM"))
        assertEquals("the finish line is still answered", 9L, early.captureDiagnostics().lines().mapNotNull { com.baba.callvault.server.encoder.FinishLine.parse(it) }.single().id)
        early.stop()
        val ordinary = session()
        ordinary.stop()
        streamEnd(ordinary).ended("closed")
        assertEquals(emptyList<String>(), read(ordinary.captureDiagnostics()))
    }

    @Test
    fun `both parsers tell the stream's end, and the engine marks its stop before it closes the stream`() {
        for ((file, field) in listOf("server/RecorderSession.kt" to "streamEnd.ended(error)", "services/recording/AudioRecordingEngine.kt" to "localStreamEnd?.ended(error)")) {
            assertTrue(file, field in G16dSource.body(file, "override fun onStreamEnd(error: String?)"))
        }
        val engine = G16dSource.text("services/recording/AudioRecordingEngine.kt")
        val marked = engine.indexOf("localStreamEnd?.stopping()")
        assertTrue("marked, then stopped", marked >= 0 && marked < engine.indexOf("scrcpyClient?.stop()", marked))
    }

    @Test
    fun `the Shizuku host keeps the same crash record as the standalone one, from its constructor on`() {
        RecorderUserService(app)
        assertNotSame("its own handler is in place", before, Thread.getDefaultUncaughtExceptionHandler())
        val ring = File(tmp.root, "ring"); val crash = File(tmp.root, "crash")
        RecorderStartupLog.recordFailure(RecorderStartupLog.Stage.UNCAUGHT, IllegalStateException("x"), 2000, 5, ring, crash)
        assertFalse("its start is over: no start-up record", ring.exists())
        assertEquals(5, RecorderCrashLog.parse(RecorderCrashLog.dump(crash))?.pid)
    }
}
