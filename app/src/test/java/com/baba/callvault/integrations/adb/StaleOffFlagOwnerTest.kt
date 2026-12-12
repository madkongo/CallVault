/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/**
 * G04-A (BabApps #434): the revival cycle drops a "the user switched it off" wish that reads stale (the switch reads on) ONLY when the user is the one
 * who switched that on. Another tool's or an unknown on never moves the wish. Through the real [AdbShell.runWdCycle].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StaleOffFlagOwnerTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AdbSettingsFault.set(app, false)
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 1)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        WdLedger.of(app).setWish(UserWdWish.WANTS_OFF, "the user switched it off")
    }

    @Test
    fun `an on by another tool does not clear the wish`() {
        WdLedger.of(app).recordChange(1, WdActor.THIRD_PARTY, "a tool")
        AdbShell.runWdCycle(app, 0)
        assertEquals(UserWdWish.WANTS_OFF, WdLedger.of(app).wish)
    }

    @Test
    fun `an on nobody explains does not clear the wish`() {
        WdLedger.of(app).recordChange(1, WdActor.UNKNOWN, "nothing says")
        AdbShell.runWdCycle(app, 0)
        assertEquals(UserWdWish.WANTS_OFF, WdLedger.of(app).wish)
    }

    @Test
    fun `an on by the user clears a stale wish`() {
        WdLedger.of(app).recordChange(1, WdActor.USER, "the user")
        AdbShell.runWdCycle(app, 0)
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
    }
}
