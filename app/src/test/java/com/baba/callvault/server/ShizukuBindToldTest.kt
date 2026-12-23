/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #701 point 3: with Shizuku chosen, a bring-up that did not bind says why in the always-on file, when that changes; through the real [RecorderBackend.ensureRunning]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuBindToldTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var running = false
    private var allowed = false

    @Before
    fun setUp() {
        ShizukuStatusRead.forgetForTest()
        RecorderConnection.forceClear(TestDropReason.R)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.isRunning() } answers { running }
        every { ShizukuBackend.hasPermission() } answers { allowed }
        every { ShizukuBackend.isInstalled(any()) } returns true
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
    }

    private fun bringUp() {
        ShizukuStatusRead.forgetForTest()
        RecorderBackend.ensureRunning(app, shizukuBindWaitMs = 1)
    }

    private fun told() = UsbDebuggingEvents.readForReport(app).orEmpty().lines().filter { "shizuku bind: " in it }.map { it.substringAfter("shizuku bind: ") }

    @Test
    fun `a bind that did not work is told when its reason changes, not at every try`() {
        repeat(3) { bringUp() }
        assertEquals(listOf("NOT_RUNNING"), told())
        running = true
        repeat(2) { bringUp() }
        assertEquals(listOf("NOT_RUNNING", "NO_PERMISSION"), told())
    }

    @Test
    fun `a success says nothing and makes the next failure new, and the lines are capped`() {
        ShizukuBindTold.forgetForTest()
        val failed = ShizukuBind.BindTimedOut
        assertEquals("shizuku bind: BIND_TIMED_OUT", ShizukuBindTold.onBindOutcome(failed)?.render())
        assertNull(ShizukuBindTold.onBindOutcome(ShizukuBind.ReadyBound))
        assertEquals("shizuku bind: BIND_TIMED_OUT", ShizukuBindTold.onBindOutcome(failed)?.render())
        val more = (1..200).count { ShizukuBindTold.onBindOutcome(if (it % 2 == 0) failed else ShizukuBind.StartFailed) != null }
        assertEquals(ShizukuBindTold.MAX_LINES - 2, more)
    }
}
