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
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G13-D2 fix r2: a failed origin read puts the exception CLASS (never its message) on the always-on timeline. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdbdChurnNoticeFailureClassTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val lines = mutableListOf<String>()

    @Before
    fun setUp() {
        mockkObject(ShizukuBackend, ShizukuOriginSample, ShizukuRestarter, TransportTimeline)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuRestarter.healAfterAdbdRestart(any(), any(), any(), any()) } returns Unit
        every { TransportTimeline.event(any(), any<SafeLine>()) } answers { lines += secondArg<SafeLine>().render(); Unit }
    }

    @After
    fun tearDown() = unmockkAll()

    private fun around() = AdbdChurnNotice.around(app, "arming", recheck = { null }, onVetoed = { }) { }

    @Test
    fun `an open that threw is said with the class of the exception and never its message`() {
        every { ShizukuOriginSample.forContext(any()) } returns
            ShizukuOrigin.Unknown(OriginWhy.SHELL_OPEN_FAILED, java.io.IOException("secret /data/app/~~X==/pkg"))
        around()
        assertTrue(lines.toString(), lines.any { it.contains("IOException") })
        assertFalse(lines.toString(), lines.any { it.contains("secret") || it.contains("/data/app") })
    }

    @Test
    fun `a failure with no exception adds no class line`() {
        every { ShizukuOriginSample.forContext(any()) } returns ShizukuOrigin.Unknown(OriginWhy.TIMED_OUT)
        around()
        assertEquals(2, lines.size)
    }
}
