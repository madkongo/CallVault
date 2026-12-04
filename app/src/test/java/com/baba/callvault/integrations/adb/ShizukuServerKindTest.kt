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
import com.baba.callvault.ui.common.offlineShizukuWarningRes
import com.baba.callvault.utils.AppLogger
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

/**
 * BabApps #519 item 1 (OP9, 2026-12-04): a ROOT Shizuku server survives an adbd restart (measured: pid 16677, uid 0, unchanged), yet the
 * dialog and the log said it stops. Both now follow the server's known uid, and an unknown uid claims neither stopped nor not stopped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuServerKindTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val logged = mutableListOf<String>()

    @Before
    fun setUp() {
        mockkObject(ShizukuBackend, ShizukuOriginSample, ShizukuRestarter, TransportTimeline, AppLogger)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuOriginSample.forContext(any()) } returns ShizukuOrigin.Unknown(OriginWhy.TIMED_OUT)
        every { ShizukuRestarter.healAfterAdbdRestart(any(), any(), any(), any()) } returns Unit
        every { TransportTimeline.event(any(), any<com.baba.callvault.utils.safelog.SafeLine>()) } returns Unit
        every { AppLogger.w(any(), any(), any()) } answers { logged += secondArg<String>(); Unit }
    }

    @After
    fun tearDown() = unmockkAll()

    private fun restartLine(probe: ShizukuProbe): String {
        every { ShizukuBackend.probe() } returns probe
        AdbdChurnNotice.around(app, "arming", recheck = { null }, onVetoed = { }) { }
        return logged.single { it.contains("adbd was restarted") }
    }

    @Test
    fun theKindFollowsTheUid() {
        assertEquals(ShizukuServerKind.ROOT, ShizukuServerKind.ofUid(0))
        assertEquals(ShizukuServerKind.SHELL, ShizukuServerKind.ofUid(2000))
        assertEquals(ShizukuServerKind.UNKNOWN, ShizukuServerKind.ofUid(null))
        assertEquals(ShizukuServerKind.UNKNOWN, ShizukuServerKind.ofUid(-1))
        assertEquals(ShizukuServerKind.UNKNOWN, ShizukuServerKind.ofUid(10123))
    }

    @Test
    fun oneProbeAnswersAllThreeStatesOfTheDialog() {
        assertEquals(null, ShizukuServerKind.ofProbe(ShizukuProbe(false, "none")))
        assertEquals(ShizukuServerKind.UNKNOWN, ShizukuServerKind.ofProbe(ShizukuProbe(true, "busy", hung = true)))
        assertEquals(ShizukuServerKind.ROOT, ShizukuServerKind.ofProbe(ShizukuProbe(true, "uid=0 version=13")))
        assertEquals(ShizukuServerKind.SHELL, ShizukuServerKind.ofProbe(ShizukuProbe(true, "uid=2000 version=13")))
        assertEquals(ShizukuServerKind.UNKNOWN, ShizukuServerKind.ofProbe(ShizukuProbe(true, "unreadable")))
    }

    @Test
    fun aRootServerIsNotSaidToHaveStopped() {
        val line = restartLine(ShizukuProbe(true, "uid=0 version=13"))
        assertTrue(line, line.contains("runs as root"))
        assertFalse(line, line.contains("which stops") || line.contains("stopped the"))
    }

    @Test
    fun aShellServerIsSaidToStop() {
        val line = restartLine(ShizukuProbe(true, "uid=2000 version=13"))
        assertTrue(line, line.contains("stops a Shizuku server running as"))
    }

    @Test
    fun anUnknownUidClaimsNeitherStoppedNorNotStopped() {
        listOf(ShizukuProbe(true, "unreadable"), ShizukuProbe(true, "busy", hung = true)).forEach { probe ->
            logged.clear()
            val line = restartLine(probe)
            assertTrue(line, line.contains("uid of the Shizuku server is unknown"))
            assertFalse(line, line.contains("which stops") || line.contains("stopped the") || line.contains("does not stop"))
        }
    }

    @Test
    fun theDialogTextFollowsTheKind() {
        val text = ShizukuServerKind.values().associateWith { app.getString(offlineShizukuWarningRes(it)) }
        assertTrue(text.getValue(ShizukuServerKind.SHELL), text.getValue(ShizukuServerKind.SHELL).contains("which stops Shizuku"))
        assertFalse(text.getValue(ShizukuServerKind.ROOT), text.getValue(ShizukuServerKind.ROOT).contains("stops Shizuku"))
        assertTrue(text.getValue(ShizukuServerKind.ROOT), text.getValue(ShizukuServerKind.ROOT).contains("root"))
        val unknown = text.getValue(ShizukuServerKind.UNKNOWN)
        assertTrue(unknown, unknown.contains("may stop Shizuku"))
        assertFalse(unknown, unknown.contains("which stops Shizuku"))
        assertEquals(3, text.values.toSet().size)
    }
}
