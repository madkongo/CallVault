/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.os.IBinder
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.BoundedCall
import io.github.muntashirakon.adb.AdbInputStream
import io.github.muntashirakon.adb.AdbStream
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * How long a parked fake read blocks if nothing gives up on it. A read that waited for the parked stream takes all of it; the
 * assertions pin the cap's own value (the log line, the constant) and keep a generous wall bound below 10 s (#167).
 */
private const val PARKED_READ_MS = 30_000L

/**
 * G06-A (BabApps #436, N2-040): the launcher's scan and kill reads have a cap that fires even when a read parks, and a
 * parked read is closed, never left holding the heavy ADB lock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LauncherScanBoundTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    /** A stream whose read blocks until it is closed, as a read on a half-dead ADB stream does. */
    private class ParkedInput(private val prefix: String = "") : InputStream() {
        val closed = CountDownLatch(1)
        private var sent = false
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!sent && prefix.isNotEmpty()) {
                sent = true
                val bytes = prefix.toByteArray()
                System.arraycopy(bytes, 0, b, off, bytes.size)
                return bytes.size
            }
            closed.await(PARKED_READ_MS, TimeUnit.MILLISECONDS)
            return -1
        }
        override fun close() { closed.countDown() }
    }

    private class FakeShell(val input: InputStream) : AutoCloseable {
        val closedFlag = AtomicBoolean(false)
        override fun close() { closedFlag.set(true); input.close() }
    }

    /** libadb's stream type, answering from [input]. */
    private fun adbInput(input: InputStream): AdbInputStream = mockk(relaxed = true) {
        every { read(any<ByteArray>()) } answers { input.read(firstArg<ByteArray>(), 0, firstArg<ByteArray>().size) }
        every { read(any<ByteArray>(), any(), any()) } answers { input.read(firstArg(), secondArg(), thirdArg()) }
        every { close() } answers { input.close() }
    }

    /** A read parked in native code does not answer an interrupt; neither does this. */
    private fun awaitIgnoringInterrupts(latch: CountDownLatch) {
        val until = System.nanoTime() + 60_000_000_000L
        while (System.nanoTime() < until) {
            try { if (latch.await(100, TimeUnit.MILLISECONDS)) return } catch (_: InterruptedException) { }
        }
    }

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        unmockkAll()
        BoundedCall.forgetForTest()
    }

    @Test
    fun `a parked read gives up at the cap, keeps what arrived and closes the stream`() {
        val parked = ParkedInput("123 app_process\n")
        val shell = FakeShell(parked)
        val said = java.util.Collections.synchronizedList(mutableListOf<String>())
        val began = System.nanoTime()
        val out = LauncherShellRead.read(com.baba.callvault.integrations.adb.BoundedName.LAUNCHER_SCAN, open = { shell }, input = { it.input }, log = { said += it.toString() }, capMs = 400)
        val tookMs = (System.nanoTime() - began) / 1_000_000
        assertTrue("took $tookMs ms: it waited for the parked read instead of giving up at its cap", tookMs < 5_000)
        assertTrue("the cap that fired is the one given (400 ms): $said", said.toList().any { it.contains("gave up after 400 ms") })
        assertEquals("123 app_process\n", out)
        assertTrue("the parked stream was closed", shell.closedFlag.get())
        assertEquals("without the end marker the scan is unknown", StaleDaemonPolicy.Probe.Unknown, StaleDaemonPolicy.parseProbe(out))
    }

    @Test
    fun `a read that shows the end marker returns at once without waiting for end of stream`() {
        val parked = ParkedInput("${StaleDaemonPolicy.END_MARKER}\n")
        val out = LauncherShellRead.read(
            com.baba.callvault.integrations.adb.BoundedName.LAUNCHER_SCAN, open = { FakeShell(parked) }, input = { it.input },
            stopWhen = { it.contains(StaleDaemonPolicy.END_MARKER) }, log = {}, capMs = 5_000,
        )
        assertEquals(StaleDaemonPolicy.Probe.Hosts(emptyList()), StaleDaemonPolicy.parseProbe(out))
    }

    @Test
    fun `while an earlier read of the same name is still parked, the next is busy and gives null`() {
        val parked = ParkedInput()
        val lines = mutableListOf<String>()
        val pool = Executors.newSingleThreadExecutor()
        try {
            // The first read's worker parks; its caller gives up but the worker keeps the slot until the stream ends.
            val slowOpen = CountDownLatch(1)
            pool.submit {
                LauncherShellRead.read(com.baba.callvault.integrations.adb.BoundedName.LAUNCHER_KILL, open = { awaitIgnoringInterrupts(slowOpen); FakeShell(parked) }, input = { it.input }, log = {}, capMs = 200)
            }.get(5, TimeUnit.SECONDS)
            val out = LauncherShellRead.read(com.baba.callvault.integrations.adb.BoundedName.LAUNCHER_KILL, open = { FakeShell(ParkedInput()) }, input = { it.input }, log = { lines += it.render() }, capMs = 200)
            assertNull(out)
            assertTrue(lines.toString(), lines.any { it.contains("unknown") })
            slowOpen.countDown()
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a launch whose kill read parks still goes on to launch, within the cap`() {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        assertTrue(SystemClock.elapsedRealtime() > 90_000L)
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        every { AdbShell.ensureConnected(any()) } returns true
        every { AdbShell.waitForShellReady(any(), any()) } returns true
        val killStream = ParkedInput()
        // G13-C: the launch command now travels over exec: (the start key goes on its stdin), so the launch is served here.
        every { AdbShell.openExec(any(), any()) } answers {
            
            val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
            RecorderConnection.onBinderReceived(mockk(relaxed = true) { every { asBinder() } returns binder })
            mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns adbInput(ParkedInput()) }
        }
        every { AdbShell.openShell(any(), any()) } answers {
            val command = secondArg<String>()
            if (command.contains("kill")) {
                mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns adbInput(killStream); every { close() } answers { killStream.close() } }
            } else {
                // The launch command: the daemon comes up and hands over its binder.
                val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
                RecorderConnection.onBinderReceived(mockk(relaxed = true) { every { asBinder() } returns binder })
                mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns adbInput(ParkedInput()) }
            }
        }
        val method = RecorderServerLauncher::class.java.declaredMethods.first { it.name == "launchWithAttempts" }.apply { isAccessible = true }
        val args: Array<Any> = if (method.parameterCount == 4) arrayOf(app, LaunchContext(BringUpCaller.OTHER), "/data/app/base.apk", 1_000L) else arrayOf(app, "/data/app/base.apk", 1_000L)

        val pool = Executors.newSingleThreadExecutor()
        try {
            val began = System.nanoTime()
            val ok = pool.submit<Boolean> { method.invoke(RecorderServerLauncher, *args) as Boolean }.get(60, TimeUnit.SECONDS)
            val tookMs = (System.nanoTime() - began) / 1_000_000
            assertTrue(ok)
            assertEquals("the launcher reads use the 1.5 s cap", 1_500L, LauncherShellRead.CAP_MS)
            assertTrue("the kill read gave up at its cap, took $tookMs ms", tookMs < 8_000)
            assertEquals("the parked kill stream was closed", 0L, killStream.closed.count)
        } finally {
            killStream.close()
            pool.shutdownNow()
        }
    }

    // ---- round 2: a parked scan through the REAL launcher; StaleDaemonClearing's rule is unchanged ----

    /** Sets up a launch past the boot grace with a growing staging session, the scan read parked, and records the shells opened. */
    private fun parkedScanLaunch(inCall: Boolean): Pair<MutableList<String>, ParkedInput> {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        SpareMemory.shared.reset()
        val staging = java.io.File.createTempFile("staging", ".m4a").apply { writeBytes(ByteArray(64)); deleteOnExit() }
        mockkObject(com.baba.callvault.services.recording.OrphanRecorderSession)
        every { com.baba.callvault.services.recording.OrphanRecorderSession.sessionStagingPath(any()) } returns staging.path
        every { com.baba.callvault.services.recording.OrphanRecorderSession.sessionCallEnded(any()) } returns false
        (app.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager).mode =
            if (inCall) android.media.AudioManager.MODE_IN_CALL else android.media.AudioManager.MODE_NORMAL
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        every { AdbShell.ensureConnected(any()) } returns true
        every { AdbShell.waitForShellReady(any(), any()) } returns true
        val opened = java.util.Collections.synchronizedList(mutableListOf<String>())
        val scanStream = ParkedInput()
        // G13-C: the launch command now travels over exec: (the start key goes on its stdin), so the launch is served here.
        every { AdbShell.openExec(any(), any()) } answers {
            opened += "launch"
            val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
            RecorderConnection.onBinderReceived(mockk(relaxed = true) { every { asBinder() } returns binder })
            mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns adbInput(ParkedInput()) }
        }
        every { AdbShell.openShell(any(), any()) } answers {
            val command = secondArg<String>()
            when {
                command.contains("for p in") -> { opened += "scan"; mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns adbInput(scanStream); every { close() } answers { scanStream.close() } } }
                command.contains("kill") -> { opened += "kill"; mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns adbInput(java.io.ByteArrayInputStream(ByteArray(0))) } }
                else -> {
                    opened += "launch"
                    val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
                    RecorderConnection.onBinderReceived(mockk(relaxed = true) { every { asBinder() } returns binder })
                    mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns adbInput(ParkedInput()) }
                }
            }
        }
        return opened to scanStream
    }

    private fun runLaunch(launch: LaunchContext): Pair<Boolean, Long> {
        val method = RecorderServerLauncher::class.java.declaredMethods.first { it.name == "launchWithAttempts" }.apply { isAccessible = true }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val began = System.nanoTime()
            val ok = pool.submit<Boolean> { method.invoke(RecorderServerLauncher, app, launch, "/data/app/base.apk", 1_000L) as Boolean }.get(60, TimeUnit.SECONDS)
            return ok to (System.nanoTime() - began) / 1_000_000
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a parked scan with a growing session during a call spares the daemon and launches nothing`() {
        val (opened, scan) = parkedScanLaunch(inCall = true)
        val launch = LaunchContext(BringUpCaller.OTHER)
        val (ok, tookMs) = runLaunch(launch)
        assertTrue("no binder came back from the spared daemon", !ok)
        assertTrue("the run says it spared a daemon", launch.sparedDaemon)
        assertEquals("only the scan was opened: no kill, no second launch", listOf("scan"), opened.toList())
        assertEquals("the parked scan stream was closed", 0L, scan.closed.count)
        assertEquals("the launcher reads use the 1.5 s cap", 1_500L, LauncherShellRead.CAP_MS)
        assertTrue("scan cap + the spared wait, took $tookMs ms", tookMs < 9_000)
    }

    @Test
    fun `a parked scan with a growing session but no call kills, then launches`() {
        val (opened, _) = parkedScanLaunch(inCall = false)
        val launch = LaunchContext(BringUpCaller.OTHER)
        val (ok, _) = runLaunch(launch)
        assertTrue(ok)
        assertTrue(!launch.sparedDaemon)
        assertEquals(listOf("scan", "kill", "launch"), opened.toList())
    }
}
