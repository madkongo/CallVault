/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Audit #10, owner rule: a real user switch-off is never read as Android's. */
class LinkChangeAttributionTest {
    private fun d(link: Boolean = true, fg: ForegroundAtOff, on: Boolean = true, unlocked: Boolean = true) =
        LinkChangeAttribution.androidDidIt(link, fg, on, unlocked)

    @Test fun `no link change is never Android's`() {
        ForegroundAtOff.values().forEach { assertFalse(d(link = false, fg = it, on = false, unlocked = false)) }
    }

    @Test fun `Settings in front is the user's even next to a link change`() {
        assertFalse(d(fg = ForegroundAtOff.SETTINGS))
        assertFalse(d(fg = ForegroundAtOff.SETTINGS, on = false))
    }

    @Test fun `another app in front with a link change is Android's`() {
        assertTrue(d(fg = ForegroundAtOff.OTHER_APP))
    }

    @Test fun `an unreadable foreground with the screen on and unlocked is the user's`() {
        assertFalse(d(fg = ForegroundAtOff.UNREADABLE))
    }

    @Test fun `an unreadable foreground with the screen off or locked is Android's`() {
        assertTrue(d(fg = ForegroundAtOff.UNREADABLE, on = false))
        assertTrue(d(fg = ForegroundAtOff.UNREADABLE, unlocked = false))
    }

    @Test fun `settings packages are recognised, other apps are not`() {
        assertTrue(LinkChangeAttribution.isSettingsPackage("com.android.settings"))
        assertTrue(LinkChangeAttribution.isSettingsPackage("com.vendor.settings"))
        assertFalse(LinkChangeAttribution.isSettingsPackage("com.whatsapp"))
        assertEquals(ForegroundAtOff.UNREADABLE, LinkChangeAttribution.classify(null))
        assertEquals(ForegroundAtOff.OTHER_APP, LinkChangeAttribution.classify("com.whatsapp"))
        assertEquals(ForegroundAtOff.SETTINGS, LinkChangeAttribution.classify("com.android.settings"))
    }

    @Test fun `the top resumed activity is read from dumpsys`() {
        val dump = "  topResumedActivity=ActivityRecord{1a2b3c u0 com.android.settings/.SubSettings t12}\n  other"
        assertEquals("com.android.settings", LinkChangeAttribution.topPackageFromDumpsys(dump))
        assertEquals("com.whatsapp", LinkChangeAttribution.topPackageFromDumpsys("  mResumedActivity: ActivityRecord{9 u10 com.whatsapp/.Main t3}"))
        assertNull(LinkChangeAttribution.topPackageFromDumpsys("nothing here"))
        assertNull(LinkChangeAttribution.topPackageFromDumpsys(null))
    }

    private val svc: String = listOf(
        "src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
        "app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
    ).map(::File).first { it.exists() }.readText()

    @Test fun `the settle step applies the attribution rule and logs the foreground evidence`() {
        val settle = svc.substring(svc.indexOf("private val settleWirelessDebuggingOffCause = Runnable {")).take(4500)
        assertTrue(settle.contains("LinkChangeAttribution.androidDidIt("))
        assertTrue(settle.contains("foreground"))
        val off = svc.substring(svc.indexOf("WirelessDebuggingOffCause.USER -> {")).take(2500)
        assertTrue(off.contains("captureForegroundAtOff("))
    }
}
