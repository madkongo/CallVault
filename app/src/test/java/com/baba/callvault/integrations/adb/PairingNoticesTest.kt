/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-C r2 (N2-070, N2-035): which notice each ending gets, the discovery cap rule and the unproven cause, run by behaviour. */
class PairingNoticesTest {

    @Test
    fun `every outcome has its own notice text`() {
        val ids = PairingOutcome.values().map { PairingNotices.failTextRes(it) }
        assertEquals("two outcomes share a notice", ids.size, ids.toSet().size)
    }

    @Test
    fun `each outcome maps to the notice written for it`() {
        assertEquals(R.string.notif_pairing_fail_no_wifi, PairingNotices.failTextRes(PairingOutcome.NO_WIFI))
        assertEquals(R.string.notif_pairing_fail_wd_never_on, PairingNotices.failTextRes(PairingOutcome.WD_NEVER_ON))
        assertEquals(R.string.notif_pairing_fail_no_dialog, PairingNotices.failTextRes(PairingOutcome.NO_DIALOG))
        assertEquals(R.string.notif_pairing_fail_wrong_code, PairingNotices.failTextRes(PairingOutcome.WRONG_CODE))
        assertEquals(R.string.notif_pairing_fail_other, PairingNotices.failTextRes(PairingOutcome.DID_NOT_FINISH))
        assertEquals(R.string.notif_pairing_fail_stuck, PairingNotices.failTextRes(PairingOutcome.STUCK))
    }

    @Test
    fun `a busy run tells the user to close and reopen the app, not just to try again`() {
        val outcome = PairingOutcome.of(PairingRun.Result.Busy)
        assertEquals(PairingOutcome.STUCK, outcome)
        assertFalse("a hung handshake and a stuck one read differently", PairingOutcome.of(PairingRun.Result.TimedOut) == outcome)
    }

    @Test
    fun `the discovery cap ends the pairing only while nothing was found or submitted`() {
        assertEquals(PairingOutcome.NO_DIALOG, PairingNotices.discoveryCapOutcome(pairingHandled = false, portFound = false))
        assertNull(PairingNotices.discoveryCapOutcome(pairingHandled = true, portFound = false))
        assertNull(PairingNotices.discoveryCapOutcome(pairingHandled = false, portFound = true))
        assertNull(PairingNotices.discoveryCapOutcome(pairingHandled = true, portFound = true))
    }

    @Test
    fun `a pairing that paired but did not connect says so, not success`() {
        assertEquals(PairingNotices.PairedNotice.SUCCESS, PairingNotices.pairedNotice(proven = true))
        assertEquals(PairingNotices.PairedNotice.UNPROVEN, PairingNotices.pairedNotice(proven = false))
    }

    @Test
    fun `the unproven cause names Wi-Fi first, then Wireless debugging, then no answer`() {
        assertEquals(UnprovenCause.NO_WIFI, UnprovenCause.of(WifiState.NOT_CONNECTED) { error("not read when Wi-Fi is already the cause") })
        assertEquals(UnprovenCause.WD_OFF, UnprovenCause.of(WifiState.CONNECTED) { false })
        assertEquals(UnprovenCause.NO_ANSWER, UnprovenCause.of(WifiState.CONNECTED) { true })
        assertEquals("an unreadable Wi-Fi is not blamed", UnprovenCause.NO_ANSWER, UnprovenCause.of(WifiState.UNKNOWN) { true })
        assertEquals(R.string.notif_pairing_cause_wd_off, UnprovenCause.WD_OFF.textRes)
    }

    @Test
    fun `the stuck notice does not ask the user to close an app whose keep-alive keeps running`() {
        val xml = listOf("src/main/res/values/strings_g04c.xml", "app/src/main/res/values/strings_g04c.xml")
            .map { java.io.File(it) }.first { it.exists() }.readText()
        val text = Regex("""<string name="notif_pairing_fail_stuck">([^<]*)</string>""").find(xml)!!.groupValues[1]
        assertFalse(text, text.contains("Close CallVault", ignoreCase = true))
        assertTrue(text, text.contains("Restart your phone"))
    }
}
