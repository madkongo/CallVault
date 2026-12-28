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
import com.baba.callvault.ProcessScope
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.RecorderCrashLog
import com.baba.callvault.server.RecorderDiagnostics
import com.baba.callvault.server.callwatch.CallWatchDump
import com.baba.callvault.services.recording.callwatch.CallWatchGate
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import com.baba.callvault.system.updates.CallInProgressGate
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

/** BabApps #701 points 4 and 9: at a fresh recorder the app tells the crash an earlier one kept and the calls its watch saw alone, once each, never while a call is up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderLeftoversTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L
    private var crash = ""
    private var watch = ""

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
        unmockkObject(CallInProgressGate, RecorderConnection)
        RecorderLeftovers.forgetForTest()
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
            every { diagnosticDump(CallWatchDump.KEY, any()) } answers { watch }
        }
    }

    private fun read(callUp: () -> Boolean = { false }, switchOn: Boolean = true) =
        RecorderLeftovers.read(app, service, CallWatchGate({ switchOn }, { 5 }), callUp) { now }

    private fun lines(text: String) = CallDecisionJournal.readForReport(app).orEmpty().lines().filter { text in it }

    private fun crashed(t: Throwable, uid: Int = 2000): String {
        RecorderCrashLog.forgetForTest()
        val file = File(tmp.newFolder(), "crash")
        assertTrue(RecorderCrashLog.record(t, "", uid, 41, file))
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
        // A call that arrives between the two reads: the watch's log is left for the next time.
        watch = dump("${now - hour}:RECORD:RECORDED:0")
        var asked = 0
        read(callUp = { asked++ > 0 })
        assertEquals(emptyList<String>(), lines("recorder's call watch:"))
    }

    private fun dump(calls: String) = "v=1;watch=LIVE;since=1;regs=none;cell=C0;cell_why=x;armed=1;spares=1;proc_visible=yes;uid_obs=yes;api=5;lock=none;switch=on;skips=;calls=$calls"
        .replace("cell=C0", "cell=${com.baba.callvault.server.callwatch.WatchCell.entries.first().name}")

    @Test
    fun `calls the app has no end for are told once with the watch's verdict, at most five, and the app's own calls are not`() {
        SetupHealthStore(app).observeCall(now - 9 * hour + 60_000) // the end of the call that began 9 h ago
        watch = dump(
            (listOf("${now - 9 * hour}:RECORD:RECORDED:0") + (8 downTo 2).map { "${now - it * hour}:SKIP_CELL(slice1):MISSED:unknown" } + "${now - hour}:APP_OWNS:APP:0").joinToString("|"),
        )
        read(); read()
        val said = lines("recorder's call watch: a call this app has no call end for:")
        assertEquals("$said", 5, said.size)
        assertTrue(said.toString(), said.all { it.endsWith("verdict=SKIP_CELL outcome=MISSED") })
        assertTrue("the newest five, oldest first: $said", "callAt=${now - 6 * hour} ms" in said.first() && "callAt=${now - 2 * hour} ms" in said.last())
        watch = dump("${now - 2 * hour}:SKIP_CELL:MISSED:0|${now - 1_000}:SOMETHING_NEW:MISSED:0")
        read()
        assertEquals("only the new one", 6, lines("recorder's call watch:").size)
        assertTrue(lines("recorder's call watch:").last().contains("verdict=NOT_MAPPED outcome=MISSED"))
    }

    @Test
    fun `with the call watch off the recorder is never asked for its log`() {
        watch = dump("${now - hour}:SKIP_CELL:MISSED:0")
        read(switchOn = false)
        verify(exactly = 0) { service.diagnosticDump(CallWatchDump.KEY, any()) }
        assertEquals(emptyList<String>(), lines("recorder's call watch:"))
    }

    @Volatile private var phoneInCall = false

    /** The real read after a call: the phone's own call state is [phoneInCall], the connected recorder is [service], and the settle time is nothing. */
    private fun withPhone() {
        RecorderLeftovers.settleMsForTest = 0L
        mockkObject(CallInProgressGate, RecorderConnection)
        every { CallInProgressGate.isCallInProgress(any()) } answers { phoneInCall }
        every { RecorderConnection.service } returns service
    }

    /** Runs [block] and waits for the coroutines it launched on the process scope. */
    private fun settled(block: () -> Unit) {
        val scope = ProcessScope.scope.coroutineContext[Job]!!
        val before = scope.children.toSet()
        block()
        runBlocking { withTimeout(20_000) { scope.children.filter { it !in before }.toList().forEach { it.join() } } }
    }

    private fun crashReads(times: Int) = verify(exactly = times) { service.diagnosticDump(RecorderCrashLog.DUMP_KEY, any()) }

    @Test
    fun `701 a recorder that came back during a call is read once, when that call has ended`() {
        withPhone()
        crash = crashed(IllegalStateException("x"))
        phoneInCall = true
        read(callUp = { phoneInCall })
        crashReads(0)
        phoneInCall = false
        settled { RecorderLeftovers.onAnyCallEnded(app) }
        assertEquals(1, lines("recorder: an exception nobody caught AFTER").size)
        crashReads(1)
        settled { RecorderLeftovers.onAnyCallEnded(app) }
        crashReads(1)
    }

    @Test
    fun `701 with two calls back to back the read waits for the second one's end`() {
        withPhone()
        crash = crashed(IllegalStateException("x"))
        phoneInCall = true
        read(callUp = { phoneInCall })
        settled { RecorderLeftovers.onAnyCallEnded(app) } // the second call is up already
        crashReads(0)
        phoneInCall = false
        settled { RecorderLeftovers.onAnyCallEnded(app) }
        crashReads(1)
        assertEquals(1, lines("recorder: an exception nobody caught AFTER").size)
    }

    @Test
    fun `701 a recorder read outside a call is not read again when a call ends`() {
        withPhone()
        crash = crashed(IllegalStateException("x"))
        read()
        settled { RecorderLeftovers.onAnyCallEnded(app) }
        crashReads(1)
    }

    @Test
    fun `701 a recorder that arrives just after the call's end, while the call still looks up, is read as well`() {
        withPhone()
        crash = crashed(IllegalStateException("x"))
        settled { RecorderLeftovers.onAnyCallEnded(app) }
        settled { read(callUp = { true }) }
        crashReads(1)
    }

    @Test
    fun `701 an app call's end asks for the read a call turned away`() {
        withPhone()
        crash = crashed(IllegalStateException("x"))
        read(callUp = { true })
        settled { VoipRecordingCoordinator.onCallEnded(app) }
        assertEquals(1, lines("recorder: an exception nobody caught AFTER").size)
    }

    @Test
    fun `701 changing between a root and a shell recorder does not tell an old crash again`() {
        val shell = crashed(IllegalStateException("x"), uid = 2000)
        Thread.sleep(5)
        val root = crashed(SecurityException("x"), uid = 0)
        listOf(shell, root, shell, root).forEach { crash = it; read() }
        assertEquals(2, lines("recorder: an exception nobody caught AFTER").size)
    }
}
