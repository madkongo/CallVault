/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** N2-019 r4b: a corrupt told-notice record never crashes the swipe or the tap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MissedNoticeSeenTest {
    private val app: android.app.Application = ApplicationProvider.getApplicationContext()

    private fun swipe(): Intent = Intent().putExtra("com.baba.callvault.extra.MISSED_NOTICE_BOOT", 1_700_000_000_000L)
        .putExtra("com.baba.callvault.extra.MISSED_NOTICE_ABOUT", 1_700_000_000_000L)

    @Test fun `a corrupt record is logged with its cause and the swipe receiver does not throw`() {
        // A String where a Long is expected: reading the record throws ClassCastException.
        app.getSharedPreferences("cv_unlock_told_notice", 0).edit().putString("boot_wall_ms", "corrupt").commit()
        val ok = runBlocking { MissedNoticeSeen.forgetSafely(app, swipe()) }
        assertFalse("handled, not thrown", ok)
        assertTrue(com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(app).orEmpty(), com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(app).orEmpty().contains("could not be counted"))
    }
}
