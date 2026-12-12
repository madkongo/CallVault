/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.PairingLoss
import com.baba.callvault.integrations.adb.WdLedger
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-C r2 (#399): a recorder binder arriving, by any path, wipes the pairing-refusal count, through the real onBinderReceived. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderConnectionPairingClearTest {
    @After
    fun tearDown() = RecorderConnection.forceClear(TestDropReason.R)

    @Test
    fun `a fresh binder clears a lost-pairing count`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        WdLedger.attach(app)
        val prefs = AppPreferences(app)
        prefs.setPairingRefusals(PairingLoss.REFUSALS_BEFORE_LOST)
        RecorderConnection.onBinderReceived(mockk(relaxed = true))
        assertEquals(0, prefs.getPairingRefusals())
        assertFalse(PairingLoss.isLost(app))
    }
}
