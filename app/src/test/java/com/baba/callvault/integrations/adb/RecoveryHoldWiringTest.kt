/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G04-C (#143, N2-123): the Situation that [AdbShell.holdsForRecovery] builds from the real prefs and the real ledger. Each input is
 * flipped alone from the one holding state, so a wrong or dropped input shows as a wrong answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecoveryHoldWiringTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun holdingState() {
        WdLedger.forgetForTest()
        val prefs = AppPreferences(app)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setCarrierRecordingEnabled(true)
        prefs.setVoipRecordingEnabled(false)
        WdLedger.of(app).recordChange(1, WdActor.OURS, "test")
    }

    @After fun clean() = WdLedger.forgetForTest()

    private fun holds(recorderUp: Boolean = false, wifi: WifiState = WifiState.CONNECTED) =
        AdbShell.holdsForRecovery(app, recorderUp = recorderUp, wifi = { wifi })

    @Test fun `built-in, recorder down, recording on, our switch, Wi-Fi up holds`() = assertTrue(holds())

    @Test fun `a recorder that is up releases`() = assertFalse(holds(recorderUp = true))

    @Test fun `Shizuku mode releases`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        assertFalse(holds())
    }

    @Test fun `recording off releases`() {
        AppPreferences(app).setCarrierRecordingEnabled(false)
        assertFalse(holds())
    }

    @Test fun `VoIP recording alone is enough to hold`() {
        AppPreferences(app).setCarrierRecordingEnabled(false)
        AppPreferences(app).setVoipRecordingEnabled(true)
        assertTrue(holds())
    }

    @Test fun `a switch that is not ours releases`() {
        WdLedger.forgetForTest()
        WdLedger.of(app).recordChange(1, WdActor.USER, "test")
        assertFalse(holds())
    }

    @Test fun `no Wi-Fi or an unknown Wi-Fi releases`() {
        assertFalse(holds(wifi = WifiState.NOT_CONNECTED))
        assertFalse(holds(wifi = WifiState.UNKNOWN))
    }

    @Test fun `a Wi-Fi read that throws releases`() =
        assertFalse(AdbShell.holdsForRecovery(app, recorderUp = false, wifi = { throw IllegalStateException() }))
}
