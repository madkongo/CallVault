/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.services.recording.KeepAliveDownNotice
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Design W3-G08 §3.2: Home's battery card (ADVISED, NEEDED) and the 4741 notice's Allow action name the same action, "allow unrestricted battery use". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdvisedAnd4741SameActionTest {

    private val context: Application = ApplicationProvider.getApplicationContext()

    @Test fun `Home battery card and the 4741 Allow open the same intent`() {
        val home = batteryAllowIntent(context)
        val notice = shadowOf(KeepAliveDownNotice.allowIntent(context)).savedIntent
        assertEquals(home.action, notice.action)
        assertEquals(home.data, notice.data)
    }

    @Test fun `both are the unrestricted-battery prompt for this app`() {
        val home = batteryAllowIntent(context)
        assertEquals(ForegroundStartGuard.bestBatteryIntent(context).action, home.action)
        val prompts = setOf(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        assertEquals(true, home.action in prompts)
    }
}
