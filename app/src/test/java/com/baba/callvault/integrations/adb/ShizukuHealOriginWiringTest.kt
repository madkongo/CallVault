/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.system.health.SilentFailureNotifier
import io.github.muntashirakon.adb.AdbStream
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import io.github.muntashirakon.adb.AdbInputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-044 through the real [ShizukuRestarter.healNow]: the heal starts a starter only from the proven install dir of the running
 * server. Only the shell, the notifications and the package list are faked. The decoy declares the Shizuku permission, like a
 * squatting app would; nothing of it may run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuHealOriginWiringTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val realDir = "/data/app/~~A==/moe.shizuku.privileged.api-B=="
    private val decoyDir = "/data/app/~~Z==/com.squat.app-Y=="
    private val real = ManagerInstall("moe.shizuku.privileged.api", "$realDir/base.apk", "$realDir/lib/arm64")
    private val decoy = ManagerInstall("com.squat.app", "$decoyDir/base.apk", "$decoyDir/lib/arm64")

    private val commands = Collections.synchronizedList(mutableListOf<String>())
    private val started = AtomicBoolean(false)

    private fun emptyStream(): AdbInputStream = mockk(relaxed = true) {
        every { read() } returns -1
        every { read(any<ByteArray>()) } returns -1
        every { read(any<ByteArray>(), any(), any()) } returns -1
    }

    private val events get() = UsbDebuggingEvents.readForReport(app).orEmpty()

    @Before
    fun setUp() {
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
        ShizukuRestarter.resetForTest()
        mockkObject(AdbShell, ShizukuBackend, SilentFailureNotifier)
        every { ShizukuBackend.isRunning() } answers { started.get() }
        every { AdbShell.ensureConnected(any()) } returns true
        every { AdbShell.forceReconnect(any()) } returns false
        every { AdbShell.asAdbUser<Any?>(any(), any(), any()) } answers { thirdArg<() -> Any?>().invoke() }
        every { AdbShell.openShell(any(), any()) } answers {
            commands += secondArg<String>()
            started.set(true)
            mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns emptyStream() }
        }
        every { SilentFailureNotifier.warnShizukuStopped(any()) } returns true
        every { SilentFailureNotifier.noteShizukuRestarted(any()) } returns true
        every { SilentFailureNotifier.warnShizukuRestartFailed(any()) } returns true
    }

    @After
    fun tearDown() {
        ShizukuRestarter.resetForTest()
        unmockkAll()
    }

    private fun heal(origin: ShizukuOrigin, installs: (Int) -> List<ManagerInstall>) {
        var call = 0
        ShizukuRestarter.managerInstalls = { installs(call++) }
        ShizukuRestarter.healNow(app, "arming off-Wi-Fi recording", underDialog = false, origin = origin)
    }

    @Test
    fun `an unproven origin starts nothing and tells the stopped state`() {
        heal(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH)) { listOf(decoy, real) }
        assertTrue("a shell ran: $commands", commands.isEmpty())
        verify(exactly = 1) { SilentFailureNotifier.warnShizukuStopped(any()) }
        verify(exactly = 0) { SilentFailureNotifier.noteShizukuRestarted(any()) }
        verify(exactly = 0) { SilentFailureNotifier.warnShizukuRestartFailed(any()) }
    }

    @Test
    fun `an unknown origin starts nothing and tells the stopped state`() {
        heal(ShizukuOrigin.Unknown(OriginWhy.ROOT_SERVER)) { listOf(real) }
        assertTrue(commands.isEmpty())
        verify(exactly = 1) { SilentFailureNotifier.warnShizukuStopped(any()) }
    }

    @Test
    fun `a proven dir that no listed package owns starts nothing`() {
        // A squatter alone on the permission list can never be started: the proven dir is not its dir.
        heal(ShizukuOrigin.Proven(realDir)) { listOf(decoy) }
        assertTrue(commands.isEmpty())
        verify(exactly = 1) { SilentFailureNotifier.warnShizukuStopped(any()) }
    }

    @Test
    fun `with a decoy beside the real manager only the real starter runs`() {
        heal(ShizukuOrigin.Proven(realDir)) { listOf(decoy, real) }
        assertTrue("no starter ran", commands.isNotEmpty())
        assertTrue("outside the proven dir: $commands", commands.all { it.contains("'$realDir/") })
        assertTrue("the decoy ran: $commands", commands.none { it.contains(decoyDir) })
        assertEquals("'$realDir/lib/arm64/libshizuku.so'", commands.first())
        verify(exactly = 1) { SilentFailureNotifier.noteShizukuRestarted(any()) }
        verify(exactly = 0) { SilentFailureNotifier.warnShizukuStopped(any()) }
    }

    @Test
    fun `a package updated into another dir between the proof and the exec is not started`() {
        // The package list is read once to choose the starter and once more right before the exec (the update race).
        val moved = real.copy(sourceDir = "/data/app/~~M==/moe.shizuku.privileged.api-N==/base.apk", nativeLibraryDir = "/data/app/~~M==/moe.shizuku.privileged.api-N==/lib/arm64")
        heal(ShizukuOrigin.Proven(realDir)) { n -> if (n == 0) listOf(real) else listOf(moved) }
        assertTrue("a shell ran: $commands", commands.isEmpty())
        verify(exactly = 1) { SilentFailureNotifier.warnShizukuStopped(any()) }
    }

    @Test
    fun `a server that answers again is left alone whatever the origin`() {
        started.set(true)
        heal(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH)) { listOf(real) }
        assertTrue(commands.isEmpty())
        verify(exactly = 0) { SilentFailureNotifier.warnShizukuStopped(any()) }
    }

    @Test
    fun `a proven origin with no starter says so, not that no process matched`() {
        // L1: the proof held; the reason line must not contradict it.
        heal(ShizukuOrigin.Proven(realDir)) { listOf(decoy) }
        assertTrue(events, events.contains("no starter found inside the proven install dir"))
        assertTrue(events, !events.contains("no running process was started from a Shizuku manager install dir"))
        assertTrue(events, !events.contains("the origin of the running server is not proven"))
    }

    @Test
    fun `an unproven origin says why on the timeline`() {
        heal(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH)) { listOf(real) }
        assertTrue(events, events.contains("the origin of the running server is not proven"))
        assertTrue(events, events.contains("no running process was started from a Shizuku manager install dir"))
    }

    @Test
    fun `the starter's own words are never logged, they carry the install path`() {
        val said = ShizukuRestarter.starterNote("info: apk path is $realDir/base.apk\ninfo: shizuku_server pid is 7921")
        assertTrue(said, !said.contains(realDir) && !said.contains("moe.shizuku") && !said.contains("7921"))
        assertEquals(ShizukuRestarter.starterNote(null), ShizukuRestarter.starterNote("   "))
    }

    @Test
    fun `a failed shell is logged by its class only`() {
        val said = ShizukuRestarter.shellFailureNote(java.io.IOException("open $realDir/lib/arm64/libshizuku.so failed"))
        assertTrue(said, !said.contains(realDir) && !said.contains("libshizuku"))
        assertTrue(said, said.contains("IOException"))
    }
}
