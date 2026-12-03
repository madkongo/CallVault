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
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R2-M1 (N2-044): the USB-config change connects BEFORE its Shizuku origin read, and that connect can switch Wireless debugging on.
 * It must therefore run inside ONE ADB lease with the read, so a veto or a throw still ends in the release (only undo switches we set).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsbDefaultConfigLeaseTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var idleDuringConnect: Boolean? = null

    @Before
    fun setUp() {
        WirelessDebuggingLease.reset()
        mockkObject(AdbShell, AdbdChurnNotice)
        every { AdbShell.ensureConnected(any()) } answers { idleDuringConnect = WirelessDebuggingLease.isIdle; false }
        every { AdbShell.releaseWirelessDebugging(any(), any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        WirelessDebuggingLease.reset()
        unmockkAll()
    }

    @Test
    fun `the connect runs under the lease and a veto still releases it`() {
        every { AdbdChurnNotice.around<Boolean?>(any(), any(), any(), any(), any(), any()) } returns null // vetoed

        val r = UsbDefaultConfig.setViaShell(app, UsbDefaultMode.CHARGING)

        assertEquals(UsbSetResult.BUSY_RECORDING, r)
        assertEquals("the connect ran outside the lease", false, idleDuringConnect)
        assertTrue(WirelessDebuggingLease.isIdle)
        verify(exactly = 1) { AdbShell.releaseWirelessDebugging(any(), any(), any(), any()) }
    }

    @Test
    fun `a throw inside still releases the lease and the switch we turned on`() {
        every { AdbdChurnNotice.around<Boolean?>(any(), any(), any(), any(), any(), any()) } throws IllegalStateException("x")

        val thrown = runCatching { UsbDefaultConfig.setViaShell(app, UsbDefaultMode.CHARGING) }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertFalse("the connect ran outside the lease", idleDuringConnect != false)
        assertTrue(WirelessDebuggingLease.isIdle)
        verify(exactly = 1) { AdbShell.releaseWirelessDebugging(any(), any(), any(), any()) }
    }
}
