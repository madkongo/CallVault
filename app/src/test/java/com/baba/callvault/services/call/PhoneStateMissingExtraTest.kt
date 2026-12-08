/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.app.Application
import android.content.Intent
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Security review 2.5.2, L3: a PHONE_STATE broadcast without EXTRA_STATE (an OEM ROM) used to throw, which kills the whole
 * process and a recording in progress with it. It is now read as unknown: nothing changes, and an always-on line says so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneStateMissingExtraTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `a phone-state broadcast without its state extra does not throw and leaves an always-on line`() {
        PhoneStateReceiver().onReceive(app, Intent(TelephonyManager.ACTION_PHONE_STATE_CHANGED))

        val log = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertTrue(log, log.contains("phone state broadcast without its state extra"))
    }
}
