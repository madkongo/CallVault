/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Who switched Wireless debugging off. Only the user's own change may make CallVault hold back.
 *
 * Measured 2026-09-14: Android writes the switch to 0 itself when it refuses our write on an untrusted
 * network, and AOSP does the same when Wi-Fi drops. Neither is the user's choice, so neither may block
 * CallVault from switching it back on later.
 */
class WirelessDebuggingOffCauseTest {

    @Test
    fun `our own write is ours`() {
        assertEquals(WirelessDebuggingOffCause.OURS, WirelessDebuggingOffCause.of(weJustTurnedItOff = true, weJustTurnedItOn = false, wifi = WifiState.CONNECTED))
    }

    @Test
    fun `off right after we turned it on is Android refusing, not the user`() {
        assertEquals(WirelessDebuggingOffCause.ANDROID_REFUSED, WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = true, wifi = WifiState.CONNECTED))
    }

    @Test
    fun `off with no wifi is Android clearing it`() {
        assertEquals(WirelessDebuggingOffCause.ANDROID_NO_WIFI, WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.NOT_CONNECTED))
    }

    @Test
    fun `off as the phone leaves a Wi-Fi network is Android, even when the next network is already up`() {
        // OP9, 2026-10-21: moving from the home Wi-Fi straight to a hotspot. Android logged "Network
        // disconnected. Disabling adbwifi." while Wi-Fi still read connected (the hotspot), and this was taken
        // for the user's tap: CallVault then refused to switch it back on for the rest of the day.
        assertEquals(
            WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED,
            WirelessDebuggingOffCause.of(
                weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.CONNECTED, wifiJustLost = true,
            ),
        )
    }

    @Test
    fun `off just after we restarted adbd is another app reacting, not the user`() {
        // A tester, POCO X7 Pro, 2026-10-22: 1.2-1.5 s after each of our tcpip arms the switch went off, every time.
        // Shizuku's watchdog restarting Shizuku is the likely writer. Taken for the user, CallVault stood down.
        assertEquals(
            WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART,
            WirelessDebuggingOffCause.of(
                weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.CONNECTED, weJustRestartedAdbd = true,
            ),
        )
    }

    @Test
    fun `Android's own causes still win over our adbd restart`() {
        assertEquals(
            WirelessDebuggingOffCause.ANDROID_NO_WIFI,
            WirelessDebuggingOffCause.of(
                weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.NOT_CONNECTED, weJustRestartedAdbd = true,
            ),
        )
    }

    @Test
    fun `anything else is unknown, not the user (BabApps #434)`() {
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.CONNECTED))
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.UNKNOWN))
    }

    @Test
    fun `only positive evidence of the user makes it the user`() {
        assertEquals(WirelessDebuggingOffCause.USER, WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.CONNECTED, userEvidence = true))
    }

    private fun cause(
        msSinceLastOn: Long? = null,
        lastOnWasOurs: Boolean = false,
        lastSeenOn: Boolean? = null,
        weJustTurnedItOff: Boolean = false,
        wifi: WifiState = WifiState.CONNECTED,
        userKnownAbsent: Boolean = false,
        userEvidence: Boolean = false,
    ) = WirelessDebuggingOffCause.of(
        weJustTurnedItOff = weJustTurnedItOff, weJustTurnedItOn = false, wifi = wifi,
        userKnownAbsent = userKnownAbsent, userEvidence = userEvidence,
        msSinceLastOn = msSinceLastOn, lastSeenOn = lastSeenOn, lastOnWasOurs = lastOnWasOurs,
    )

    @Test
    fun `off 1_4 s after an on we did not make is Android's revert, not the user`() {
        // OP9 C99: the on came from a shell, Wi-Fi read connected, and Android reverted it 1.4 s later.
        assertEquals(WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON, cause(msSinceLastOn = 1_400, lastSeenOn = true, lastOnWasOurs = true))
    }

    @Test
    fun `off just inside the window is still Android`() {
        assertEquals(WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON, cause(msSinceLastOn = 2_999, lastSeenOn = true, lastOnWasOurs = true))
    }

    @Test
    fun `off at 3 s or later after an on is no longer a revert, and nothing says it was the user`() {
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(msSinceLastOn = 3_000, lastSeenOn = true))
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(msSinceLastOn = 5_000, lastSeenOn = true))
    }

    @Test
    fun `off with no on ever seen is unknown, not the user`() {
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause())
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(lastSeenOn = true))
    }

    @Test
    fun `an off while the last seen value was already off is not a user action`() {
        // The on was coalesced away; there is no switch left for the user to turn off.
        assertEquals(WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF, cause(lastSeenOn = false, userKnownAbsent = true))
    }

    @Test
    fun `a coalesced on-off pair with the probe unanswered is asked about, not dismissed (R4-3)`() {
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(lastSeenOn = false))
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(lastSeenOn = false, userEvidence = true))
    }

    @Test
    fun `our own off still wins over the new rules`() {
        assertEquals(WirelessDebuggingOffCause.OURS, cause(weJustTurnedItOff = true, msSinceLastOn = 100, lastSeenOn = false))
    }

    @Test
    fun `the older named causes keep their reason`() {
        assertEquals(WirelessDebuggingOffCause.ANDROID_NO_WIFI, cause(msSinceLastOn = 100, lastSeenOn = true, wifi = WifiState.NOT_CONNECTED))
    }

    // --- L1: the revival cycle's own off (then on) is never read as the user's choice ---

    @Test
    fun `a cycle's own off, and an Android revert of its on, are not the user`() {
        assertEquals(WirelessDebuggingOffCause.OURS, WirelessDebuggingOffCause.of(weJustTurnedItOff = true, weJustTurnedItOn = false, wifi = WifiState.CONNECTED))
        // another write landed in the 1.5 s gap and the "off" value slot now says on: still not USER
        assertEquals(WirelessDebuggingOffCause.ANDROID_REFUSED, WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = true, wifi = WifiState.CONNECTED))
    }

    @Test
    fun `the cycle marks its own off before writing it and never sets the user-off flag`() {
        val src = java.io.File(listOf(
            "src/main/java/com/baba/callvault/integrations/adb/AdbShell.kt",
            "app/src/main/java/com/baba/callvault/integrations/adb/AdbShell.kt",
        ).first { java.io.File(it).exists() }).readText()
        val a = src.indexOf("AdbdRevival.CYCLE_WIRELESS_DEBUGGING -> {")
        val end = src.indexOf("val deadline = android.os.SystemClock.elapsedRealtime() + ADBD_REVIVE_WAIT_MS", a)
        val cycle = src.substring(a, end)
        // The off write moved into cycleOffWrite (BabApps #407): the cycle calls it, and it marks before it writes.
        assertTrue(cycle.contains("runWdCycle(context"))
        val helperStart = src.indexOf("internal fun cycleOffWrite(context: Context): CycleOff {")
        val helper = src.substring(helperStart, src.indexOf("\n    }\n", helperStart))
        assertTrue(helper.indexOf("markOwnWirelessDebuggingWrite(0)") in 0 until helper.indexOf("AdbSettingsWriter.write("))
        assertTrue(!cycle.contains("setWirelessDebuggingTurnedOffByUser(true)"))
        assertTrue(!helper.contains("setWirelessDebuggingTurnedOffByUser(true)"))
    }

    @Test
    fun `off while the phone shuts down is Android's, a proof for the restore rules, and our own off still wins`() {
        val shutdown = WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.CONNECTED, duringShutdown = true)
        assertEquals(WirelessDebuggingOffCause.ANDROID_SHUTDOWN, shutdown)
        assertTrue(WirelessDebuggingReading.isProofOfNonUserOff(shutdown))
        assertEquals(
            WirelessDebuggingOffCause.OURS,
            WirelessDebuggingOffCause.of(weJustTurnedItOff = true, weJustTurnedItOn = false, wifi = WifiState.CONNECTED, duringShutdown = true),
        )
    }

    @Test
    fun `a quick off after an on that was not ours is not Android's revert`() {
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(msSinceLastOn = 1_400, lastSeenOn = true, lastOnWasOurs = false))
    }

    @Test
    fun `a third party needs the user known absent by default, the safe side`() {
        val base = WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.CONNECTED, thirdPartyEvidence = true)
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, base)
        assertEquals(
            WirelessDebuggingOffCause.THIRD_PARTY,
            WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.CONNECTED, thirdPartyEvidence = true, userKnownAbsent = true),
        )
    }
}
