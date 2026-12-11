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
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-044, the sampling half (W3-G13 §4.3): the origin of the running server is read BEFORE the adbd restart, the caller's own last
 * veto is asked AFTER that read (audit #15: the veto stays "asked last"), and the origin goes to the heal by value.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdbdChurnNoticeOriginTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val proven = ShizukuOrigin.Proven("/data/app/~~A==/moe.shizuku.privileged.api-B==")
    private val events = mutableListOf<String>()
    private val healOrigin = slot<ShizukuOrigin>()

    @Before
    fun setUp() {
        mockkObject(ShizukuBackend, ShizukuOriginSample, ShizukuRestarter)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuOriginSample.forContext(any()) } answers { events += "sample"; proven }
        every { ShizukuRestarter.healAfterAdbdRestart(any(), any(), any(), capture(healOrigin)) } answers { events += "heal" }
    }

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun `the origin is read first, then the veto is asked, then the restart runs`() {
        val r = AdbdChurnNotice.around(app, "arming", recheck = { events += "recheck"; null }, onVetoed = { "vetoed" }) {
            events += "block"; "done"
        }
        assertEquals("done", r)
        assertEquals(listOf("sample", "recheck", "block", "heal"), events)
    }

    @Test
    fun `a veto after the read means the restart never runs and no heal is asked for`() {
        val r = AdbdChurnNotice.around(app, "arming", recheck = { events += "recheck"; CallBlock.CALL_UP }, onVetoed = { "vetoed:${it.name}" }) {
            events += "block"; "done"
        }
        assertEquals("vetoed:CALL_UP", r)
        assertEquals(listOf("sample", "recheck"), events)
        verify(exactly = 0) { ShizukuRestarter.healAfterAdbdRestart(any(), any(), any(), any()) }
    }

    @Test
    fun `a veto that throws is read as unreadable, never as clear`() {
        val r = AdbdChurnNotice.around(app, "arming", recheck = { throw IllegalStateException("x") }, onVetoed = { "vetoed:${it.name}" }) {
            events += "block"; "done"
        }
        assertEquals("vetoed:UNREADABLE", r)
        assertEquals(listOf("sample"), events)
    }

    @Test
    fun `the proven origin reaches the heal by value`() {
        AdbdChurnNotice.around(app, "arming", recheck = { null }, onVetoed = { 0 }) { 1 }
        assertEquals(proven, healOrigin.captured)
    }

    @Test
    fun `a read that throws never stops the restart and reaches the heal as unknown`() {
        every { ShizukuOriginSample.forContext(any()) } throws IllegalStateException("x")
        val r = AdbdChurnNotice.around(app, "arming", recheck = { null }, onVetoed = { 0 }) { 1 }
        assertEquals(1, r)
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER), healOrigin.captured)
    }

    @Test
    fun `with no server answering nothing is read and nothing is healed`() {
        every { ShizukuBackend.isRunning() } returns false
        val r = AdbdChurnNotice.around(app, "arming", recheck = { events += "recheck"; null }, onVetoed = { 0 }) { events += "block"; 1 }
        assertEquals(1, r)
        assertEquals(listOf("recheck", "block"), events)
        verify(exactly = 0) { ShizukuOriginSample.forContext(any()) }
    }
}
