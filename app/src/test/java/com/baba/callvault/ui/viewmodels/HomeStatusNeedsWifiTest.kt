package com.baba.callvault.ui.viewmodels

import com.baba.callvault.integrations.adb.UsbDebuggingState
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.services.recording.ReadinessNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps item 115: Home said "Ready" while the recorder was down with no Wi-Fi and off-Wi-Fi recording off. */
class HomeStatusNeedsWifiTest {

    private fun notice(
        wifi: WifiState,
        usb: UsbDebuggingState = UsbDebuggingState.UNKNOWN,
        loopbackArmed: Boolean = false,
        offlineOn: Boolean = false,
    ) = ReadinessNotice.of(
        ready = false, recoveryStuck = false, usbDebugging = usb, wirelessDebuggingOn = false, wifi = wifi,
        loopbackArmed = loopbackArmed, hasGrant = true, wirelessDebuggingOffByUser = false, enforced = false,
        offlineRecordingOn = offlineOn, phonePermissionOff = false,
    )

    @Test
    fun needsWifiComesBeforeReadyAndRecoveryStuck() {
        val order = HomeViewModel.HomeStatus.values().toList()
        assertTrue(order.indexOf(HomeViewModel.HomeStatus.NEEDS_WIFI) < order.indexOf(HomeViewModel.HomeStatus.READY))
        assertTrue(order.indexOf(HomeViewModel.HomeStatus.NEEDS_WIFI) < order.indexOf(HomeViewModel.HomeStatus.RECOVERY_STUCK))
        assertFalse(HomeViewModel.HomeStatus.NEEDS_WIFI.isReady)
    }

    private fun status(n: ReadinessNotice) = HomeViewModel.statusForNotice(n)

    @Test
    fun theReportedStateIsFlagged() {
        // A Pixel 8 tester's phone: no Wi-Fi, recorder down, off-Wi-Fi recording off, USB debugging unreadable (Android 17).
        val n = notice(WifiState.NOT_CONNECTED)
        assertEquals(ReadinessNotice.NEEDS_WIFI_TO_RESTART, n)
        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI, status(n))
    }

    @Test
    fun usbDebuggingOffWithNoWifiIsFlaggedToo() {
        val n = notice(WifiState.NOT_CONNECTED, usb = UsbDebuggingState.OFF)
        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI, status(n))
    }

    @Test
    fun noWifiIsFlaggedWhateverTheOffWifiSwitchSays() {
        // C97: with the switch ON the keep-alive still stands down (nothing to dial) and the notification says down.
        val n = notice(WifiState.NOT_CONNECTED, usb = UsbDebuggingState.OFF, offlineOn = true)
        assertEquals(ReadinessNotice.NEEDS_WIFI, n)
        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI, status(n))
        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI, status(ReadinessNotice.NEEDS_WIFI_TO_RESTART))
    }

    @Test
    fun wirelessDebuggingTurnedOffByTheUserIsDownNotReady() {
        assertEquals(HomeViewModel.HomeStatus.WD_OFF_BY_USER, status(ReadinessNotice.WD_OFF_BY_USER))
        assertFalse(HomeViewModel.HomeStatus.WD_OFF_BY_USER.isReady)
    }

    @Test
    fun wirelessDebuggingOffByTheUserWithUsbDebuggingAlreadyOnDoesNotTellThemToTurnUsbOn() {
        val s = HomeViewModel.statusForNotice(ReadinessNotice.WD_OFF_BY_USER, usbDebuggingOn = true)
        assertEquals(HomeViewModel.HomeStatus.WD_OFF_BY_USER_USB_ON, s)
        assertFalse(s!!.isReady)
        assertEquals(
            HomeViewModel.HomeStatus.WD_OFF_BY_USER,
            HomeViewModel.statusForNotice(ReadinessNotice.WD_OFF_BY_USER, usbDebuggingOn = false),
        )
        assertEquals(null, HomeViewModel.statusForNotice(ReadinessNotice.STARTING, usbDebuggingOn = true))
    }

    @Test
    fun wifiUpIsNotFlagged() {
        assertEquals(null, status(notice(WifiState.CONNECTED)))
    }

    @Test
    fun unreadableWifiIsNotEvidence() {
        assertEquals(null, status(notice(WifiState.UNKNOWN)))
    }

    @Test
    fun noticesThatSayStartingOrReadyAreNotFlagged() {
        for (n in listOf(ReadinessNotice.READY, ReadinessNotice.READY_OFFLINE_PAUSED, ReadinessNotice.STARTING)) {
            assertEquals("$n", null, status(n))
        }
    }

    @Test
    fun aSourceThatAnswersThenGoesNullIsReadOnlyOnce() {
        var reads = 0
        val flaky = { if (reads++ == 0) HomeViewModel.HomeStatus.NEEDS_WIFI else null }

        val shown = HomeViewModel.pickConfiguredStatus(recorderDown = flaky, battery = { null }, recoveryStuck = { false })

        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI, shown)
        assertEquals(1, reads)
    }

    @Test
    fun theOrderIsRecorderDownThenBatteryThenStuckThenReady() {
        val battery = HomeViewModel.HomeStatus.BATTERY_EXEMPTION_ADVISED
        assertEquals(battery, HomeViewModel.pickConfiguredStatus({ null }, { battery }, { true }))
        assertEquals(HomeViewModel.HomeStatus.RECOVERY_STUCK, HomeViewModel.pickConfiguredStatus({ null }, { null }, { true }))
        assertEquals(HomeViewModel.HomeStatus.READY, HomeViewModel.pickConfiguredStatus({ null }, { null }, { false }))
    }

    @Test
    fun samsungAutoBlockerIsNamedOnTheCardAndInferredIsWordedApart() {
        assertEquals(HomeViewModel.HomeStatus.AUTO_BLOCKER, HomeViewModel.statusForNotice(ReadinessNotice.AUTO_BLOCKER))
        assertEquals(
            HomeViewModel.HomeStatus.AUTO_BLOCKER_MAYBE,
            HomeViewModel.statusForNotice(ReadinessNotice.AUTO_BLOCKER, autoBlockerInferred = true),
        )
        assertFalse(HomeViewModel.HomeStatus.AUTO_BLOCKER.isReady)
        assertFalse(HomeViewModel.HomeStatus.AUTO_BLOCKER_MAYBE.isReady)
    }

    @Test
    fun microphoneAccessOffOutranksBatteryAndReadyButNotARecorderThatIsDown() {
        val mic = HomeViewModel.HomeStatus.MIC_OFF
        val battery = HomeViewModel.HomeStatus.BATTERY_EXEMPTION_ADVISED
        assertEquals(mic, HomeViewModel.pickConfiguredStatus({ null }, { battery }, { false }, micOff = { mic }))
        assertEquals(mic, HomeViewModel.pickConfiguredStatus({ null }, { null }, { false }, micOff = { mic }))
        assertEquals(
            HomeViewModel.HomeStatus.NEEDS_WIFI,
            HomeViewModel.pickConfiguredStatus({ HomeViewModel.HomeStatus.NEEDS_WIFI }, { null }, { false }, micOff = { mic }),
        )
        assertFalse(mic.isReady)
    }

    @Test
    fun `while nobody knows who switched it off the card asks, with the same tap`() {
        val s = HomeViewModel.statusForNotice(ReadinessNotice.WD_OFF_BY_USER, usbDebuggingOn = false, askingWho = true)
        assertEquals(HomeViewModel.HomeStatus.WD_OFF_ASKING, s)
        assertFalse(HomeViewModel.HomeStatus.WD_OFF_ASKING.isReady)
        assertEquals(com.baba.callvault.R.string.notif_readiness_wd_off_asking_text, HomeViewModel.HomeStatus.WD_OFF_ASKING.suggestionResId)
    }

    // ---- BabApps #554 H-2: the Home card speaks S-6 / S-7 / S-13 ----

    @Test
    fun `554 - offline on - a proven restart reads S-6, no proof reads S-7, never 'turn on Keep recording off Wi-Fi'`() {
        val words = com.baba.callvault.services.recording.ReadinessWifiWords.RestartWords::class.java.enumConstants!!
        val byWord = words.associateWith { HomeViewModel.statusForNotice(ReadinessNotice.NEEDS_WIFI_TO_RESTART, restartWords = it) }
        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI_RESTARTED, byWord.getValue(com.baba.callvault.services.recording.ReadinessWifiWords.RestartWords.RESTARTED))
        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI_UNTIL, byWord.getValue(com.baba.callvault.services.recording.ReadinessWifiWords.RestartWords.NO_PROOF))
        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI, byWord.getValue(com.baba.callvault.services.recording.ReadinessWifiWords.RestartWords.TODAY))
        assertEquals(com.baba.callvault.R.string.readiness_restart_title, HomeViewModel.HomeStatus.NEEDS_WIFI_RESTARTED.titleResId)
        assertEquals(com.baba.callvault.R.string.readiness_until_wifi_title, HomeViewModel.HomeStatus.NEEDS_WIFI_UNTIL.titleResId)
        assertEquals(com.baba.callvault.R.string.readiness_wifi_card_body, HomeViewModel.HomeStatus.NEEDS_WIFI_UNTIL.suggestionResId)
    }

    @Test
    fun `554 - the Allow-this-Wi-Fi card reads S-12 and S-13`() {
        assertEquals(com.baba.callvault.R.string.readiness_allow_wifi_title, HomeViewModel.HomeStatus.WIFI_ALLOW_PROMPT.titleResId)
        assertEquals(com.baba.callvault.R.string.readiness_allow_wifi_card_body, HomeViewModel.HomeStatus.WIFI_ALLOW_PROMPT.suggestionResId)
    }
    @Test
    fun `554 R2-M1 - with offline recording on, no Wi-Fi card tells the user to turn it on`() {
        val w = com.baba.callvault.services.recording.ReadinessWifiWords.RestartWords::class.java.enumConstants!!
        val restarted = w.single { it.name == "RESTARTED" }
        val noProof = w.single { it.name == "NO_PROOF" }
        for (n in listOf(ReadinessNotice.NEEDS_WIFI, ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED)) {
            assertEquals(n.name, HomeViewModel.HomeStatus.NEEDS_WIFI_RESTARTED, HomeViewModel.statusForNotice(n, restartWords = restarted))
            assertEquals(n.name, HomeViewModel.HomeStatus.NEEDS_WIFI_UNTIL, HomeViewModel.statusForNotice(n, restartWords = noProof))
            // Offline off: the old card, whose "Keep recording off Wi-Fi" advice is true there.
            assertEquals(n.name, HomeViewModel.HomeStatus.NEEDS_WIFI, HomeViewModel.statusForNotice(n))
        }
        // The live-recorder flag (USB off, Wi-Fi gone) uses the same mapping.
        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI_UNTIL, needsWifiStatus(noProof))
        assertEquals(HomeViewModel.HomeStatus.NEEDS_WIFI, needsWifiStatus(w.single { it.name == "TODAY" }))
    }
}
