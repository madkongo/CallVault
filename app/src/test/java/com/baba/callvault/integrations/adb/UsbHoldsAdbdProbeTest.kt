/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.ReadinessNoticeText
import com.baba.callvault.ui.viewmodels.HomeViewModel
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BabApps #681 (design 681 r1 §6): Wireless debugging went off, then the recorder died with adbd stopped while USB debugging
 * reads on and off-Wi-Fi recording is on. The report (51) pattern: WD off 11:33:00.954, recorder died 11:33:01.138 (184 ms).
 */
class UsbHoldsAdbdProbeTest {

    private val context = mockk<Context>(relaxed = true)
    private val lines = mutableListOf<SafeLine>()
    private var facts = reported()

    private fun reported(
        offlineOn: Boolean = true,
        usb: UsbDebuggingState = UsbDebuggingState.ON,
        adbd: AdbdState = AdbdState.STOPPED,
        chargeOnlyAdb: Int? = 0,
        wifi: WifiState = WifiState.NOT_CONNECTED,
    ) = UsbHoldsAdbdProbe.Facts(offlineOn, usb, adbd, chargeOnlyAdb, wifi)

    @Before
    fun setUp() {
        UsbHoldsAdbdProbe.resetForTest()
        UsbHoldsAdbdProbe.read = { facts }
        UsbHoldsAdbdProbe.log = { _, l -> lines += l }
    }

    @After
    fun tearDown() = UsbHoldsAdbdProbe.resetForTest()

    private fun notHolding() = UsbHoldsAdbdProbe.verdict == UsbHoldsAdbdProbe.Verdict.NOT_HOLDING
    private fun count(t: AdbLines) = lines.count { it.template == t }

    @Test
    fun wdOffThenDeathWithin1500msWithUsbOnAndAdbdStoppedSetsNotHolding() {
        UsbHoldsAdbdProbe.onWdOff(context, 10_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_184)
        assertTrue(notHolding())
        assertEquals(1, count(AdbLines.UH_NOT_HOLDING))
        assertTrue(lines.single().render(), lines.single().render().contains("184 ms apart"))
    }

    @Test
    fun deathBeforeWdOffAlsoMatches() {
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_000)
        UsbHoldsAdbdProbe.onWdOff(context, 10_300)
        assertTrue(notHolding())
    }

    @Test
    fun gapOf1500msMatchesAndOver1500msDoesNot() {
        UsbHoldsAdbdProbe.onWdOff(context, 10_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 11_501)
        assertFalse(notHolding())
        UsbHoldsAdbdProbe.onWdOff(context, 20_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 21_500)
        assertTrue(notHolding())
    }

    @Test
    fun usbUnknownOrOffDoesNotMatch() {
        for (usb in listOf(UsbDebuggingState.UNKNOWN, UsbDebuggingState.OFF)) {
            UsbHoldsAdbdProbe.resetForTest()
            UsbHoldsAdbdProbe.read = { facts }
            UsbHoldsAdbdProbe.log = { _, l -> lines += l }
            facts = reported(usb = usb)
            UsbHoldsAdbdProbe.onWdOff(context, 10_000)
            UsbHoldsAdbdProbe.onRecorderDied(context, 10_100)
            assertFalse(usb.name, notHolding())
        }
        assertEquals(0, count(AdbLines.UH_NOT_HOLDING))
    }

    @Test
    fun adbdRunningDoesNotMatch() {
        facts = reported(adbd = AdbdState.RUNNING)
        UsbHoldsAdbdProbe.onWdOff(context, 10_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_100)
        assertFalse(notHolding())
    }

    @Test
    fun offlineOffDoesNotMatch() {
        facts = reported(offlineOn = false)
        UsbHoldsAdbdProbe.onWdOff(context, 10_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_100)
        assertFalse(notHolding())
    }

    @Test
    fun aliveTickWithAdbdRunningOffWifiClears() {
        UsbHoldsAdbdProbe.onWdOff(context, 10_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_100)
        facts = reported(adbd = AdbdState.RUNNING, wifi = WifiState.NOT_CONNECTED)
        UsbHoldsAdbdProbe.onAliveTick(context)
        assertFalse(notHolding())
        assertEquals(1, count(AdbLines.UH_CLEARED))
    }

    @Test
    fun aliveTickOnWifiKeepsTheVerdict() {
        UsbHoldsAdbdProbe.onWdOff(context, 10_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_100)
        facts = reported(adbd = AdbdState.RUNNING, wifi = WifiState.CONNECTED)
        UsbHoldsAdbdProbe.onAliveTick(context)
        assertTrue(notHolding())
        assertEquals(0, count(AdbLines.UH_CLEARED))
    }

    @Test
    fun adviceHiddenWhenChargeOnlyReadsOneAndShownWhenZeroOrAbsent() {
        UsbHoldsAdbdProbe.onWdOff(context, 10_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_100)
        facts = reported(chargeOnlyAdb = 0)
        assertTrue(UsbHoldsAdbdProbe.showsAdvice(context))
        facts = reported(chargeOnlyAdb = null)
        assertTrue(UsbHoldsAdbdProbe.showsAdvice(context))
        facts = reported(chargeOnlyAdb = 1)
        assertFalse(UsbHoldsAdbdProbe.showsAdvice(context))
        facts = reported(offlineOn = false)
        assertFalse(UsbHoldsAdbdProbe.showsAdvice(context))
    }

    @Test
    fun theNoticeTextNamesTheSettingOnlyWhileThePatternWasSeen() {
        val before = ReadinessNoticeText.textNow(context, ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED)
        assertEquals(R.string.notif_readiness_needs_wifi_adbd_stopped_text, before)
        UsbHoldsAdbdProbe.onWdOff(context, 10_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_100)
        assertEquals(R.string.readiness_usb_not_holding_text, ReadinessNoticeText.textNow(context, ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED))
        assertEquals(R.string.readiness_usb_not_holding_text, ReadinessNoticeText.downTextNow(context, ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED))
    }

    @Test
    fun theHomeCardForTheStoppedAdbdNoticeNamesTheSettingWhenFlagged() {
        assertEquals(
            HomeViewModel.HomeStatus.NEEDS_WIFI_USB_NOT_HOLDING,
            HomeViewModel.statusForNotice(ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED, usbNotHolding = true),
        )
        assertEquals(
            HomeViewModel.HomeStatus.NEEDS_WIFI,
            HomeViewModel.statusForNotice(ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED, usbNotHolding = false),
        )
        assertEquals(R.string.readiness_usb_not_holding_text, HomeViewModel.HomeStatus.NEEDS_WIFI_USB_NOT_HOLDING.suggestionResId)
    }

    @Test
    fun onePairGivesOneLineAndCannotMatchTwice() {
        UsbHoldsAdbdProbe.onWdOff(context, 10_000)
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_100)
        UsbHoldsAdbdProbe.onRecorderDied(context, 10_200) // a second death of the relaunch, same WD off
        assertEquals(1, count(AdbLines.UH_NOT_HOLDING))
    }
}
