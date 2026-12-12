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
import io.github.muntashirakon.adb.AdbInputStream
import io.github.muntashirakon.adb.AdbStream
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G13-D2 fix r2: the REAL sample (ShizukuOriginSample.forContext, nothing of it mocked but the ADB stack under it) is called the way
 * the three restarting paths call it: from the thread that holds the ADB lease / lock, inside AdbdChurnNotice.around. The fake
 * AdbShell refuses a shell open from any other thread, like the real stack did on the emulator (2026-12-03, SHELL_OPEN_FAILED in 3 of 3).
 * The proven origin must reach the heal on each path's thread model.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdbdChurnSampleThreadModelTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val dir = "/data/app/~~A==/moe.shizuku.privileged.api-B=="
    private val healOrigin = slot<ShizukuOrigin>()
    private var leaseHolder: Thread? = null
    private val refusals = mutableListOf<String>()
    private val never = java.util.concurrent.CountDownLatch(1)

    @Before
    fun setUp() {
        mockkObject(AdbShell, ShizukuBackend, ShizukuRestarter, CallBlockReason, AdbConnectionManager.Companion)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuBackend.probe() } returns ShizukuProbe(true, "uid=2000 version=13")
        every { ShizukuBackend.managerInstalls(any()) } returns listOf(ManagerInstall("moe.shizuku.privileged.api", "$dir/base.apk", "$dir/lib/arm64"))
        every { CallBlockReason.nowInLock(any()) } returns null
        every { ShizukuRestarter.healAfterAdbdRestart(any(), any(), any(), capture(healOrigin)) } returns Unit
        every { AdbConnectionManager.getInstance(any()) } returns mockk(relaxed = true) { every { isConnected } returns true }
        every { AdbShell.openShell(any(), any()) } answers {
            if (Thread.currentThread() !== leaseHolder) {
                refusals += Thread.currentThread().name
                throw IOException("refused: this thread does not hold the ADB lease")
            }
            val bytes = ByteArrayInputStream("hit:$dir\nend\n".toByteArray())
            // Like libadb with output and close arrived together: the data is delivered and the stream then never ends for the reader.
            val input = mockk<AdbInputStream>(relaxed = true) {
                every { read(any<ByteArray>()) } answers { bytes.read(firstArg<ByteArray>()).let { if (it >= 0) it else { never.await(); -1 } } }
                every { read(any<ByteArray>(), any(), any()) } answers {
                    bytes.read(firstArg<ByteArray>(), secondArg(), thirdArg()).let { if (it >= 0) it else { never.await(); -1 } }
                }
            }
            mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns input }
        }
    }

    @After
    fun tearDown() {
        never.countDown()
        BoundedCall.forgetForTest()
        unmockkAll()
    }

    private fun aroundOn(thread: Thread, what: String) {
        var failure: Throwable? = null
        val t = Thread({
            leaseHolder = Thread.currentThread()
            try {
                AdbdChurnNotice.around(app, what, recheck = { null }, onVetoed = { }) { }
            } catch (e: Throwable) { failure = e }
        }, thread.name)
        t.start(); t.join(20_000)
        failure?.let { throw it }
    }

    private fun assertProvenReachedTheHeal(path: String) {
        assertEquals("$path: refused opens on $refusals", emptyList<String>(), refusals)
        assertEquals("$path: the heal must get the proven origin", ShizukuOrigin.Proven(dir), healOrigin.captured)
    }

    @Test
    fun `the USB-config path's lease thread gets a proven origin`() {
        aroundOn(Thread("cv-usb-config"), "changing the Default USB Configuration")
        assertProvenReachedTheHeal("usb-config")
    }

    @Test
    fun `the off-Wi-Fi arm's lock thread gets a proven origin`() {
        aroundOn(Thread("cv-arm"), "arming off-Wi-Fi recording")
        assertProvenReachedTheHeal("arm")
    }

    @Test
    fun `the disarm's lock thread gets a proven origin`() {
        aroundOn(Thread("cv-disarm"), "closing the off-Wi-Fi listener")
        assertProvenReachedTheHeal("disarm")
    }
}
