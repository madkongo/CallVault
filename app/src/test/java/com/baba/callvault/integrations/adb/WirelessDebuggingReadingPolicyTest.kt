/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #407 review: which reading of Wireless debugging to believe, and when an off is proven not to be the user's. */
class WirelessDebuggingReadingPolicyTest {

    @Test
    fun `an app read of on is the truth on any build`() {
        assertEquals(WdState.ON, WirelessDebuggingReading.resolve(appRaw = 1, redactable = true, shell = null))
        assertEquals(WdState.ON, WirelessDebuggingReading.resolve(appRaw = 1, redactable = false, shell = null))
    }

    @Test
    fun `where the read can be redacted a zero is only believed when the shell says the same`() {
        assertEquals(WdState.OFF, WirelessDebuggingReading.resolve(appRaw = 0, redactable = true, shell = 0))
        assertEquals(WdState.ON, WirelessDebuggingReading.resolve(appRaw = 0, redactable = true, shell = 1))
        assertEquals(WdState.UNKNOWN, WirelessDebuggingReading.resolve(appRaw = 0, redactable = true, shell = null))
        assertEquals(WdState.UNKNOWN, WirelessDebuggingReading.resolve(appRaw = null, redactable = true, shell = null))
    }

    @Test
    fun `where the read cannot be redacted a zero is an off, and no recorder is asked`() {
        assertEquals(WdState.OFF, WirelessDebuggingReading.resolve(appRaw = 0, redactable = false, shell = null))
    }

    @Test
    fun `only Android's or our own doing proves an off is not the user's`() {
        listOf(
            WirelessDebuggingOffCause.OURS, WirelessDebuggingOffCause.ANDROID_REFUSED, WirelessDebuggingOffCause.ANDROID_NO_WIFI,
            WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED, WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART,
        ).forEach { assertTrue("$it", WirelessDebuggingReading.isProofOfNonUserOff(it)) }
        // A reverted on leaves the user's earlier off in force; it explains nothing about who turned it off.
        assertFalse(WirelessDebuggingReading.isProofOfNonUserOff(WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON))
        assertFalse(WirelessDebuggingReading.isProofOfNonUserOff(WirelessDebuggingOffCause.USER))
        assertFalse(WirelessDebuggingReading.isProofOfNonUserOff(WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF))
    }

    @Test
    fun `the settled verdict proves it only when it is not the user's`() {
        assertFalse(WirelessDebuggingReading.isProofOfNonUserOff(WirelessDebuggingSettledVerdict.USER))
        assertTrue(WirelessDebuggingReading.isProofOfNonUserOff(WirelessDebuggingSettledVerdict.ANDROID_WIFI_DROPPED))
    }

    @Test
    fun `a redacted build is one where the shell reads on and the app does not`() {
        assertTrue(WirelessDebuggingReading.disagreesAsRedacted(appRaw = 0, shell = 1))
        assertTrue(WirelessDebuggingReading.disagreesAsRedacted(appRaw = null, shell = 1))
        assertFalse(WirelessDebuggingReading.disagreesAsRedacted(appRaw = 1, shell = 1))
        assertFalse(WirelessDebuggingReading.disagreesAsRedacted(appRaw = 0, shell = 0))
        assertFalse(WirelessDebuggingReading.disagreesAsRedacted(appRaw = 0, shell = null))
    }
}
