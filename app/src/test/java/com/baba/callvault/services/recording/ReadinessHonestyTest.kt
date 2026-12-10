/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.UsbDebuggingState
import com.baba.callvault.integrations.adb.WifiState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** G04-D (#115): Ready is not said while the only transport needs Wi-Fi and Wi-Fi is gone. */
class ReadinessHonestyTest {

    private fun honest(n: ReadinessNotice, wifi: WifiState, usb: UsbDebuggingState) = ReadinessNotice.honestAboutWifi(n, wifi, usb)

    @Test
    fun `ready with no Wi-Fi and USB debugging proven off says needs Wi-Fi`() {
        assertEquals(ReadinessNotice.NEEDS_WIFI, honest(ReadinessNotice.READY, WifiState.NOT_CONNECTED, UsbDebuggingState.OFF))
        assertEquals(ReadinessNotice.NEEDS_WIFI, honest(ReadinessNotice.READY_OFFLINE_PAUSED, WifiState.NOT_CONNECTED, UsbDebuggingState.OFF))
        assertEquals(ReadinessNotice.NEEDS_WIFI, honest(ReadinessNotice.MIC_OFF, WifiState.NOT_CONNECTED, UsbDebuggingState.OFF))
        assertEquals(ReadinessNotice.NEEDS_WIFI, honest(ReadinessNotice.PHONE_PERMISSION_OFF, WifiState.NOT_CONNECTED, UsbDebuggingState.OFF))
    }

    @Test
    fun `ready stays ready when anything is not a positive reading`() {
        // Wi-Fi up, Wi-Fi unreadable, USB debugging on, USB debugging unreadable (Android 17 redaction): none of them is evidence.
        assertEquals(ReadinessNotice.READY, honest(ReadinessNotice.READY, WifiState.CONNECTED, UsbDebuggingState.OFF))
        assertEquals(ReadinessNotice.READY, honest(ReadinessNotice.READY, WifiState.UNKNOWN, UsbDebuggingState.OFF))
        assertEquals(ReadinessNotice.READY, honest(ReadinessNotice.READY, WifiState.NOT_CONNECTED, UsbDebuggingState.ON))
        assertEquals(ReadinessNotice.READY, honest(ReadinessNotice.READY, WifiState.NOT_CONNECTED, UsbDebuggingState.UNKNOWN))
    }

    @Test
    fun `a notice that is not ready is never touched`() {
        for (n in ReadinessNotice.entries.filter { it !in setOf(ReadinessNotice.READY, ReadinessNotice.READY_OFFLINE_PAUSED, ReadinessNotice.MIC_OFF, ReadinessNotice.PHONE_PERMISSION_OFF) }) {
            assertEquals(n, honest(n, WifiState.NOT_CONNECTED, UsbDebuggingState.OFF))
        }
    }

    @Test
    fun `the cause table itself still lets ready win`() {
        // [ReadinessNotice.of] is unchanged: the honesty is a separate step, applied by ReadinessNoticeText.current.
        val of = ReadinessNotice.of(
            ready = true, recoveryStuck = true, usbDebugging = UsbDebuggingState.OFF, wirelessDebuggingOn = false, wifi = WifiState.NOT_CONNECTED,
            loopbackArmed = false, hasGrant = true, wirelessDebuggingOffByUser = false, enforced = false, offlineRecordingOn = false,
            phonePermissionOff = false,
        )
        assertEquals(ReadinessNotice.READY, of)
    }

    @Test
    fun `the notification rule applies the honesty and Home asks it for a live recorder`() {
        val text = listOf("src/main/java/com/baba/callvault/services/recording/ReadinessNotice.kt", "app/src/main/java/com/baba/callvault/services/recording/ReadinessNotice.kt")
            .map(::File).first { it.exists() }.readText()
        assertEquals(true, text.contains("return ReadinessNotice.honestAboutWifi(notice, wifi, usbDebugging)"))
        // Home's recorder-down rule moved out of HomeViewModel (FILE_SIZE) into HomeRecorderDownStatus.kt, unchanged.
        val home = listOf("src/main/java/com/baba/callvault/ui/viewmodels/HomeRecorderDownStatus.kt", "app/src/main/java/com/baba/callvault/ui/viewmodels/HomeRecorderDownStatus.kt")
            .map(::File).first { it.exists() }.readText()
        assertEquals(true, home.contains("ReadinessNoticeText.current(appContext, ready = true) == ReadinessNotice.NEEDS_WIFI"))
    }
}
