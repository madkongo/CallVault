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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which readiness notice the permanent notification shows.
 *
 * #23, #24 and #39 all sat on "Call recorder starting up…" while recovery could not succeed. "Starting"
 * is a claim that it will finish; it may only be shown while a restart is still possible.
 * See docs/dev-notes/2026-09-14-debugging-switches-model.md for the measured rules.
 */
class ReadinessNoticeTest {

    private fun of(
        ready: Boolean = false,
        stuck: Boolean = false,
        usbOn: Boolean = true,
        wdOn: Boolean = false,
        wifi: WifiState = WifiState.CONNECTED,
        loopbackArmed: Boolean = false,
        hasGrant: Boolean = true,
        wdOffByUser: Boolean = false,
        enforced: Boolean = false,
        offlineOn: Boolean = false,
        pairingLost: Boolean = false,
        noService: Boolean = false,
        autoBlocked: Boolean = false,
        micOff: Boolean = false,
        phoneOff: Boolean = false,
    ) = ReadinessNotice.of(
        ready, stuck,
        // The tests were written when this was a boolean. `true` is a proven ON and `false` a proven OFF,
        // which is exactly what those cases meant; the unreadable third state gets its own tests below.
        if (usbOn) UsbDebuggingState.ON else UsbDebuggingState.OFF,
        wdOn, wifi, loopbackArmed, hasGrant, wdOffByUser, enforced, offlineOn, pairingLost, noService, autoBlocked, micOff,
        phonePermissionOff = phoneOff,
    )

    private fun ofUnknownUsb(
        ready: Boolean = false,
        wdOn: Boolean = false,
        wifi: WifiState = WifiState.CONNECTED,
        loopbackArmed: Boolean = false,
        hasGrant: Boolean = true,
        wdOffByUser: Boolean = false,
        offlineOn: Boolean = false,
    ) = ReadinessNotice.of(
        ready, false, UsbDebuggingState.UNKNOWN, wdOn, wifi, loopbackArmed, hasGrant, wdOffByUser, false, offlineOn,
        phonePermissionOff = false,
    )

    @Test
    fun `ready wins over everything`() {
        assertEquals(ReadinessNotice.READY, of(ready = true, stuck = true, usbOn = false, wifi = WifiState.NOT_CONNECTED))
    }

    @Test
    fun `an ordinary relaunch reads as starting`() {
        assertEquals(ReadinessNotice.STARTING, of())
    }

    @Test
    fun `usb off and no wifi cannot recover, whatever the wireless switch reads`() {
        // Android clears Wireless debugging off Wi-Fi, so "turn one back on" would be wrong advice here.
        assertEquals(ReadinessNotice.NEEDS_WIFI, of(usbOn = false, wdOn = true, wifi = WifiState.NOT_CONNECTED))
        assertEquals(ReadinessNotice.NEEDS_WIFI, of(usbOn = false, wdOn = false, wifi = WifiState.NOT_CONNECTED))
    }

    @Test
    fun `usb on without an armed loopback still needs wifi to restart`() {
        // Measured as T3: the recorder stayed down off Wi-Fi and the old notice said "starting up".
        assertEquals(ReadinessNotice.NEEDS_WIFI_TO_RESTART, of(usbOn = true, wifi = WifiState.NOT_CONNECTED))
    }

    @Test
    fun `usb on with an armed loopback restarts off wifi`() {
        // Measured as T5b: relaunched over the loopback in under a second.
        assertEquals(ReadinessNotice.STARTING, of(usbOn = true, wifi = WifiState.NOT_CONNECTED, loopbackArmed = true))
    }

    @Test
    fun `both off on wifi is recoverable by the app itself`() {
        assertEquals(ReadinessNotice.STARTING, of(usbOn = false, wdOn = false))
    }

    @Test
    fun `both off without the grant needs the user`() {
        assertEquals(ReadinessNotice.NO_DEBUGGING, of(usbOn = false, wdOn = false, hasGrant = false))
    }

    @Test
    fun `an unknown wifi state is not evidence of no wifi`() {
        assertEquals(ReadinessNotice.STARTING, of(usbOn = false, wdOn = true, wifi = WifiState.UNKNOWN))
    }

    @Test
    fun `a tripped recovery streak stops claiming it is starting`() {
        assertEquals(ReadinessNotice.STUCK, of(stuck = true))
    }

    @Test
    fun `a named cause outranks the generic stuck notice`() {
        assertEquals(ReadinessNotice.NEEDS_WIFI, of(stuck = true, usbOn = false, wdOn = true, wifi = WifiState.NOT_CONNECTED))
    }

    @Test
    fun `a wireless switch the user turned off is named, not retried`() {
        assertEquals(ReadinessNotice.WD_OFF_BY_USER, of(usbOn = false, wdOn = false, wdOffByUser = true))
    }

    @Test
    fun `with the opt-in setting on, it is simply starting again`() {
        assertEquals(ReadinessNotice.STARTING, of(usbOn = false, wdOn = false, wdOffByUser = true, enforced = true))
    }

    @Test
    fun `after a reboot the switch is borrowable, so recovery is not declared impossible`() {
        // The 2026-09-19 deadlock. A reboot clears the off-Wi-Fi listener, the "user turned it off" flag
        // survives it, and this notice is what told the keep-alive to stop trying. With off-Wi-Fi
        // recording on and USB debugging on, one transient write gets the listener back -- so the honest
        // notice is "starting", not "you turned it off and nothing else can help".
        assertEquals(
            ReadinessNotice.STARTING,
            of(usbOn = true, wdOn = false, loopbackArmed = false, wdOffByUser = true, offlineOn = true),
        )
    }

    @Test
    fun `a user who has not enabled off-Wi-Fi recording is still simply obeyed`() {
        // Nothing to re-arm, so there is nothing to borrow the switch for and the notice stands.
        assertEquals(
            ReadinessNotice.WD_OFF_BY_USER,
            of(usbOn = true, wdOn = false, loopbackArmed = false, wdOffByUser = true, offlineOn = false),
        )
    }

    @Test
    fun `usb on with an armed loopback does not need the wireless switch at all`() {
        assertEquals(ReadinessNotice.STARTING, of(usbOn = true, wdOn = false, wdOffByUser = true, loopbackArmed = true))
    }

    @Test
    fun `off-wifi recording without usb debugging is ready, but paused`() {
        assertEquals(ReadinessNotice.READY_OFFLINE_PAUSED, of(ready = true, usbOn = false, offlineOn = true))
    }

    @Test
    fun `off-wifi recording with usb debugging is plainly ready`() {
        assertEquals(ReadinessNotice.READY, of(ready = true, usbOn = true, offlineOn = true))
    }

    // ---- Android 17: the setting reads off but nothing proves it. Nothing may be asserted. ----

    @Test
    fun `an unreadable USB switch off Wi-Fi does not claim the user has no way back`() {
        // This is the one that cost calls: NEEDS_WIFI makes the keep-alive stand down, so an off-Wi-Fi
        // phone with USB debugging actually ON would silently stop relaunching the recorder.
        assertEquals(
            ReadinessNotice.NEEDS_WIFI_TO_RESTART,
            ofUnknownUsb(wifi = WifiState.NOT_CONNECTED, loopbackArmed = false),
        )
    }

    @Test
    fun `an unreadable USB switch never reads as no debugging at all`() {
        // NO_DEBUGGING tells the user nothing is on. With the setting redacted that would be a guess.
        assertEquals(ReadinessNotice.STARTING, ofUnknownUsb(wdOn = false, hasGrant = false))
    }

    @Test
    fun `an unreadable USB switch does not tell an off-Wi-Fi user their recording is paused`() {
        assertEquals(ReadinessNotice.READY, ofUnknownUsb(ready = true, offlineOn = true))
    }

    // Issue #43: Android forgot CallVault's pairing. The permanent notification must say so, because the
    // user may never open the app — "starting up" would promise a restart that cannot happen.

    @Test
    fun `a lost pairing is named instead of starting up`() {
        assertEquals(ReadinessNotice.PAIRING_LOST, of(pairingLost = true))
    }

    @Test
    fun `a lost pairing outranks the generic stuck notice`() {
        assertEquals(ReadinessNotice.PAIRING_LOST, of(stuck = true, pairingLost = true))
    }

    @Test
    fun `a working recorder is ready even if refusals were counted`() {
        assertEquals(ReadinessNotice.READY, of(ready = true, pairingLost = true))
    }

    @Test
    fun `no Wi-Fi is said first, because pairing again needs Wi-Fi`() {
        assertEquals(ReadinessNotice.NEEDS_WIFI, of(usbOn = false, wifi = WifiState.NOT_CONNECTED, pairingLost = true))
    }

    @Test
    fun `the user-off text names the real fix for the state of USB debugging`() {
        assertEquals(
            com.baba.callvault.R.string.notif_readiness_wd_off_by_user_text,
            ReadinessNoticeText.text(ReadinessNotice.WD_OFF_BY_USER),
        )
        assertEquals(
            com.baba.callvault.R.string.notif_readiness_wd_off_by_user_text,
            ReadinessNoticeText.text(ReadinessNotice.WD_OFF_BY_USER, usbDebuggingOn = false),
        )
        assertEquals(
            com.baba.callvault.R.string.notif_readiness_wd_off_by_user_usb_on_text,
            ReadinessNoticeText.text(ReadinessNotice.WD_OFF_BY_USER, usbDebuggingOn = true),
        )
        // Other notices ignore USB state.
        assertEquals(
            ReadinessNoticeText.text(ReadinessNotice.STUCK),
            ReadinessNoticeText.text(ReadinessNotice.STUCK, usbDebuggingOn = true),
        )
    }

    // BabApps item 143: a Pixel 8 sat on Wi-Fi for three hours with the recorder down and Wireless debugging
    // publishing no connect service, and the notice said "starting up". Name the one thing a person can do.

    @Test
    fun `Wi-Fi up, Wireless debugging on, recorder down and no connect service asks for the Allow tap`() {
        assertEquals(ReadinessNotice.WIFI_UP_ALLOW_PROMPT, of(wdOn = true, wifi = WifiState.CONNECTED, noService = true))
    }

    @Test
    fun `the Allow notice outranks the generic stuck notice`() {
        assertEquals(ReadinessNotice.WIFI_UP_ALLOW_PROMPT, of(wdOn = true, stuck = true, noService = true))
    }

    @Test
    fun `without a run of no-service failures the ordinary notice stays`() {
        assertEquals(ReadinessNotice.STARTING, of(wdOn = true, wifi = WifiState.CONNECTED, noService = false))
    }

    @Test
    fun `no Wi-Fi is still said as no Wi-Fi, not as an Allow tap`() {
        assertEquals(ReadinessNotice.NEEDS_WIFI_TO_RESTART, of(wdOn = true, wifi = WifiState.NOT_CONNECTED, noService = true))
    }

    @Test
    fun `an unreadable Wi-Fi state is not evidence for the Allow notice`() {
        assertEquals(ReadinessNotice.STARTING, of(wdOn = true, wifi = WifiState.UNKNOWN, noService = true))
    }

    @Test
    fun `the user's own Wireless debugging off is named before the Allow notice`() {
        assertEquals(ReadinessNotice.WD_OFF_BY_USER, of(wdOn = false, wdOffByUser = true, noService = true))
    }

    @Test
    fun `a working recorder is ready whatever the no-service run says`() {
        assertEquals(ReadinessNotice.READY, of(ready = true, wdOn = true, noService = true))
    }

    @Test
    fun `with the off-Wi-Fi listener armed the Allow notice does not apply`() {
        assertEquals(ReadinessNotice.STARTING, of(wdOn = true, loopbackArmed = true, noService = true))
    }

    @Test
    fun `Samsung Auto Blocker is named when the recorder is down, ahead of the switch and Wi-Fi notices (BabApps 418)`() {
        assertEquals(ReadinessNotice.AUTO_BLOCKER, of(autoBlocked = true))
        assertEquals(ReadinessNotice.AUTO_BLOCKER, of(autoBlocked = true, usbOn = false, wifi = WifiState.NOT_CONNECTED))
        assertEquals(ReadinessNotice.AUTO_BLOCKER, of(autoBlocked = true, wdOffByUser = true, stuck = true, pairingLost = true))
    }

    @Test
    fun `a ready recorder is never called blocked`() {
        assertEquals(ReadinessNotice.READY, of(ready = true, autoBlocked = true))
    }

    @Test
    fun `a ready recorder with Microphone access off says so (BabApps 409)`() {
        assertEquals(ReadinessNotice.MIC_OFF, of(ready = true, micOff = true))
        assertEquals(ReadinessNotice.MIC_OFF, of(ready = true, micOff = true, offlineOn = true, usbOn = false))
    }

    @Test
    fun `a recorder that is down keeps its own more actionable notice over the microphone one`() {
        assertEquals(ReadinessNotice.NEEDS_WIFI, of(ready = false, micOff = true, usbOn = false, wifi = WifiState.NOT_CONNECTED))
        assertEquals(ReadinessNotice.READY, of(ready = true, micOff = false))
    }

    @Test
    fun `while nobody knows who switched it off the words ask, they do not say you turned it off`() {
        assertEquals(
            com.baba.callvault.R.string.notif_readiness_wd_off_asking_text,
            ReadinessNoticeText.text(ReadinessNotice.WD_OFF_BY_USER, usbDebuggingOn = false, askingWho = true),
        )
        assertEquals(
            com.baba.callvault.R.string.notif_readiness_wd_off_asking_text,
            ReadinessNoticeText.text(ReadinessNotice.WD_OFF_BY_USER, usbDebuggingOn = true, askingWho = true),
        )
    }

    // --- G04-B, #391 off Wi-Fi (design W1-G04 §2.2: the default until D5) ---

    @Test fun `off Wi-Fi with the listener armed and adbd stopped says only Wi-Fi can restart adbd`() {
        fun n(adbdStopped: Boolean, usbOn: Boolean = true, armed: Boolean = true) = ReadinessNotice.of(
            ready = false, recoveryStuck = false, usbDebugging = if (usbOn) UsbDebuggingState.ON else UsbDebuggingState.OFF,
            wirelessDebuggingOn = false, wifi = WifiState.NOT_CONNECTED, loopbackArmed = armed, hasGrant = true,
            wirelessDebuggingOffByUser = false, enforced = false, offlineRecordingOn = true, adbdStopped = adbdStopped, phonePermissionOff = false,
        )
        assertEquals(ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED, n(adbdStopped = true))
        assertEquals("adbd running keeps the old answer", ReadinessNotice.STARTING, n(adbdStopped = false))
        assertEquals("USB off is the plain NEEDS_WIFI", ReadinessNotice.NEEDS_WIFI, n(adbdStopped = true, usbOn = false))
        assertEquals(ReadinessNotice.NEEDS_WIFI_TO_RESTART, n(adbdStopped = true, armed = false))
        assertEquals(com.baba.callvault.R.string.notif_readiness_needs_wifi_adbd_stopped_text, ReadinessNoticeText.text(ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED))
    }

    // ---- G04-E (#124, design §7.4): "only during calls" idle between calls is ready, not a fault ----

    private fun armed(
        ready: Boolean = false, wifi: WifiState = WifiState.CONNECTED, pairingLost: Boolean = false, hasGrant: Boolean = true,
        wdOffByUser: Boolean = false, autoBlocked: Boolean = false, stuck: Boolean = false, usbOn: Boolean = false,
        trust: com.baba.callvault.integrations.adb.DuringCallsWdPolicy.Trust? = com.baba.callvault.integrations.adb.DuringCallsWdPolicy.Trust.TRUSTED,
        unreadable: Boolean = false,
    ) = ReadinessNotice.of(
        ready, stuck, if (usbOn) UsbDebuggingState.ON else UsbDebuggingState.OFF, false, wifi, false, hasGrant, wdOffByUser, false, false,
        pairingLost = pairingLost, autoBlocked = autoBlocked, phonePermissionOff = false, duringCalls = true, duringCallsTrust = trust,
        duringCallsNetworkUnreadable = unreadable,
    )

    @Test
    fun `the mode idle with a down recorder reads ready for calls, with no relaunch or alert cause`() {
        assertEquals(ReadinessNotice.ARMED_FOR_CALLS, armed())
        assertEquals(ReadinessNotice.ARMED_FOR_CALLS, armed(stuck = true))
    }

    @Test
    fun `ready is said only on a network known to allow it (a claim about now)`() {
        val trust = com.baba.callvault.integrations.adb.DuringCallsWdPolicy.Trust.entries.associateBy { it.name }
        assertEquals(ReadinessNotice.ARMED_FOR_CALLS, armed(trust = trust.getValue("TRUSTED")))
        assertEquals("never judged: being checked, not ready", ReadinessNotice.ARMED_CHECKING, armed(trust = trust.getValue("NEVER_PROBED")))
        assertEquals("not known (or its identity cannot be read): being checked, not ready", ReadinessNotice.ARMED_CHECKING, armed(trust = null))
        assertEquals("refused: the user has to allow it", ReadinessNotice.ARMED_NEEDS_ALLOW, armed(trust = trust.getValue("REFUSED")))
    }

    @Test
    fun `a network whose identity cannot be read is said so, never checking and never ready`() {
        assertEquals(ReadinessNotice.ARMED_NETWORK_UNREADABLE, armed(trust = null, unreadable = true))
        assertEquals("what is known of a network we cannot read is nothing", ReadinessNotice.ARMED_NETWORK_UNREADABLE, armed(trust = com.baba.callvault.integrations.adb.DuringCallsWdPolicy.Trust.TRUSTED, unreadable = true))
        assertEquals(com.baba.callvault.R.string.g04e_notif_armed_unreadable_text, ReadinessNoticeText.text(ReadinessNotice.ARMED_NETWORK_UNREADABLE))
        assertEquals(com.baba.callvault.R.string.notif_readiness_down_title, ReadinessNoticeText.title(ReadinessNotice.ARMED_NETWORK_UNREADABLE))
        assertTrue(ReadinessNotice.DURING_CALLS_IDLE.contains(ReadinessNotice.ARMED_NETWORK_UNREADABLE))
        assertEquals("no Wi-Fi is still the no-Wi-Fi notice", ReadinessNotice.ARMED_FOR_CALLS_NO_WIFI, armed(wifi = WifiState.NOT_CONNECTED, unreadable = true))
    }

    @Test
    fun `without the grant the mode is never ready, with or without Wi-Fi`() {
        assertEquals(ReadinessNotice.NO_DEBUGGING, armed(hasGrant = false, wifi = WifiState.NOT_CONNECTED))
        assertEquals(ReadinessNotice.NO_DEBUGGING, armed(hasGrant = false))
        assertEquals("a restored choice on a phone with the grant still works", ReadinessNotice.ARMED_FOR_CALLS_NO_WIFI, armed(wifi = WifiState.NOT_CONNECTED))
    }

    @Test
    fun `the checking and allow notices have their own words and no recorder-down alert`() {
        assertEquals(com.baba.callvault.R.string.g04e_notif_armed_checking_text, ReadinessNoticeText.text(ReadinessNotice.ARMED_CHECKING))
        assertEquals(com.baba.callvault.R.string.g04e_notif_armed_allow_text, ReadinessNoticeText.text(ReadinessNotice.ARMED_NEEDS_ALLOW))
        assertEquals(com.baba.callvault.R.string.notif_readiness_down_title, ReadinessNoticeText.title(ReadinessNotice.ARMED_NEEDS_ALLOW))
        assertTrue(ReadinessNotice.DURING_CALLS_IDLE.containsAll(listOf(ReadinessNotice.ARMED_CHECKING, ReadinessNotice.ARMED_NEEDS_ALLOW)))
    }

    @Test
    fun `the mode off Wi-Fi says so instead of needing Wi-Fi`() {
        assertEquals(ReadinessNotice.ARMED_FOR_CALLS_NO_WIFI, armed(wifi = WifiState.NOT_CONNECTED))
    }

    @Test
    fun `what makes arming impossible still outranks it`() {
        assertEquals(ReadinessNotice.AUTO_BLOCKER, armed(autoBlocked = true))
        assertEquals(ReadinessNotice.PAIRING_LOST, armed(pairingLost = true))
        assertEquals(ReadinessNotice.NO_DEBUGGING, armed(hasGrant = false))
        assertEquals(ReadinessNotice.WD_OFF_BY_USER, armed(wdOffByUser = true))
    }

    @Test
    fun `a live recorder is plain ready in the mode too`() {
        assertEquals(ReadinessNotice.READY, armed(ready = true))
    }

    @Test
    fun `without the mode nothing changes`() {
        assertEquals(ReadinessNotice.STARTING, of())
    }
}
