/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemProperties

/**
 * BabApps #484 F0c round 2 (review M3): the always-on property readers, read through the real `SystemProperties` of the
 * Robolectric image: `adbdDescribedForReport` and `systemPropertyForReport` print the words and USB functions as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdbShellReportGoldenTest {

    @Test
    fun `adbd is described as its state and its raw word`() {
        ShadowSystemProperties.override("init.svc.adbd", "stopped")
        assertEquals("STOPPED(raw=stopped)", AdbShell.adbdDescribedForReport().toString())
        ShadowSystemProperties.override("init.svc.adbd", "restarting")
        assertEquals("UNKNOWN(raw=restarting)", AdbShell.adbdDescribedForReport().toString())
    }

    @Test
    fun `sys usb config keeps adb among the functions, and an unknown one reads as other`() {
        ShadowSystemProperties.override("sys.usb.config", "mtp,adb,acm")
        assertEquals("mtp,adb,acm", AdbShell.systemPropertyForReport("sys.usb.config").toString())
        ShadowSystemProperties.override("sys.usb.state", "mtp,vendor_x,adb")
        assertEquals("mtp,<other:8>,adb", AdbShell.systemPropertyForReport("sys.usb.state").toString())
    }
}
