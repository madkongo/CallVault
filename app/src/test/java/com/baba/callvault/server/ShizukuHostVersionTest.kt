/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.BuildConfig
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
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
import rikka.shizuku.Shizuku

/**
 * W3-G05 §14.3: the version of the host the app last bound is recorded on each ACCEPTED Shizuku delivery and on no other. A refused
 * delivery (a stopped binding, a mode that left Shizuku) must not write it: the record says which host the app really adopted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuHostVersionTest {

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val liveBinder = mockk<IBinder>(relaxed = true) { every { pingBinder() } returns true }
    private val name = ComponentName("com.baba.callvault", "RecorderUserService")

    @Before
    fun setUp() {
        mockkStatic(Shizuku::class)
        every { Shizuku.pingBinder() } returns true
        every { Shizuku.checkSelfPermission() } returns PackageManager.PERMISSION_GRANTED
        every { Shizuku.unbindUserService(any(), any(), any()) } returns Unit
        RecorderConnection.forceClear(TestDropReason.R)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        AppPreferences(app).setShizukuHostVersion(0)
        ShizukuBackend.attach(app)
    }

    @After
    fun tearDown() {
        ShizukuBackend.stop(remove = true)
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
    }

    private fun bind(): ServiceConnection {
        val conn = slot<ServiceConnection>()
        every { Shizuku.bindUserService(any(), capture(conn)) } returns Unit
        assertTrue(ShizukuBackend.start().ok)
        return conn.captured
    }

    @Test
    fun `an accepted delivery records this build's version`() {
        bind().onServiceConnected(name, liveBinder)

        assertTrue(RecorderConnection.isConnected)
        assertEquals(BuildConfig.VERSION_CODE, ShizukuHostVersion.recorded(app))
        assertFalse(ShizukuHostVersion.changed(app))
    }

    @Test
    fun `a delivery to a stopped binding records nothing`() {
        val stopped = bind()
        ShizukuBackend.stop(remove = true)

        stopped.onServiceConnected(name, liveBinder)

        assertEquals(0, ShizukuHostVersion.recorded(app))
        assertTrue(ShizukuHostVersion.changed(app))
    }

    @Test
    fun `a delivery of a dead binder records nothing`() {
        val conn = bind()

        conn.onServiceConnected(name, mockk<IBinder>(relaxed = true) { every { pingBinder() } returns false })

        assertEquals(0, ShizukuHostVersion.recorded(app))
    }

    @Test
    fun `another recorded version reads as changed`() {
        AppPreferences(app).setShizukuHostVersion(BuildConfig.VERSION_CODE - 1)
        assertTrue(ShizukuHostVersion.changed(app))
        assertFalse(ShizukuHostVersion.changed(app, current = BuildConfig.VERSION_CODE - 1))
    }
}
