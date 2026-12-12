/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.system.updates.OffWifiUpdateHold.Verdict
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-D (#116 a): an update is held when the recorder could not come back off Wi-Fi; the second tap goes ahead. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OffWifiUpdateHoldTest {

    private fun d(builtIn: Boolean = true, wifi: WifiState = WifiState.NOT_CONNECTED, armed: Boolean = false, told: Boolean = false) =
        OffWifiUpdateHold.decide(builtIn, wifi, armed, told)

    @Test
    fun `built-in mode, no Wi-Fi and nothing armed holds the install`() {
        assertEquals(Verdict.HOLD, d())
    }

    @Test
    fun `the second tap on the same release installs anyway`() {
        assertEquals(Verdict.INSTALL_OVERRIDDEN, d(told = true))
    }

    @Test
    fun `an armed off-Wi-Fi listener, Wi-Fi up, an unreadable Wi-Fi state or Shizuku mode never hold`() {
        assertEquals(Verdict.INSTALL, d(armed = true))
        assertEquals(Verdict.INSTALL, d(wifi = WifiState.CONNECTED))
        assertEquals(Verdict.INSTALL, d(wifi = WifiState.UNKNOWN))
        assertEquals(Verdict.INSTALL, d(builtIn = false))
        assertEquals(Verdict.INSTALL, d(told = true, wifi = WifiState.CONNECTED))
    }

    @Test
    fun `the told release is remembered per release and survives a new instance`() {
        val app: Application = ApplicationProvider.getApplicationContext()
        val store = OffWifiUpdateHoldStore(app)
        assertFalse(store.toldFor("v2.5.3"))
        store.markTold("v2.5.3")
        assertTrue(OffWifiUpdateHoldStore(app).toldFor("v2.5.3"))
        assertFalse(OffWifiUpdateHoldStore(app).toldFor("v2.5.4"))
        store.clear()
    }

    @Test
    fun `the manager asks the hold after the download is verified and before anything is shown or marked`() {
        val src = listOf("src/main/java/com/baba/callvault/system/updates/UpdateManager.kt", "app/src/main/java/com/baba/callvault/system/updates/UpdateManager.kt")
            .map(::File).first { it.exists() }.readText()
        val hold = src.indexOf("OffWifiUpdateHold.evaluate(")
        assertTrue(hold > src.indexOf("ApkVerifier.isValidUpdate("))
        assertTrue(hold < src.indexOf("UpdateNotifications.showInstalling(context)"))
        assertTrue(hold < src.indexOf("preferences.setPendingUpdateTag(release.tag)"))
    }
}
