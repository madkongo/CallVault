/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #695: the recorder's answer to "is the live carrier call a Wi-Fi call?", from Telecom's own call property. */
class WifiCallingFactsTest {

    /** A carrier call line in the shape measured by E0 (cv-a14), with the property list [props]. */
    private fun carrier(props: String, state: String = "ACTIVE", id: Int = 1) =
        "    [Call id=TC@$id, state=$state, tpac=ComponentInfo{com.android.phone/com.android.services.telephony.TelephonyConnectionService}, 1, UserHandle{0}, " +
            "cmgr=ComponentInfo{com.android.phone/com.android.services.telephony.TelephonyConnectionService}, 1, UserHandle{0}, handle=tel:*****00, vidst=A, " +
            "childs(0), has_parent(false), cap=[ hld sup_hld mut], prop=[$props]], voip=false"

    private fun appCall(id: Int = 2) =
        "    [Call id=TC@$id, state=ACTIVE, tpac=ComponentInfo{com.whatsapp/com.whatsapp.voipcalling.SelfManagedConnectionService}, 1, UserHandle{0}, cap=[ hld], prop=[ self_mng]], voip=true"

    private fun dump(vararg calls: String) = "CallsManager:\n  mCalls:\n" + calls.joinToString("\n") + "\n\n  mCallAudioManager:\n"

    @Test fun `a carrier call with Telecoms wifi property is a Wi-Fi call`() {
        assertEquals(WifiTransport.WIFI to WifiWhy.PROP_WIFI, WifiCallingFacts.callTransport(dump(carrier(" HD wifi"))))
    }

    @Test fun `a carrier call without it is a mobile call an emulators empty list included`() {
        assertEquals(WifiTransport.MOBILE to WifiWhy.NO_PROP_WIFI, WifiCallingFacts.callTransport(dump(carrier(" HD"))))
        assertEquals(WifiTransport.MOBILE to WifiWhy.NO_PROP_WIFI, WifiCallingFacts.callTransport(dump(carrier(""))))
    }

    @Test fun `an app call listed beside it proves nothing`() {
        assertEquals(WifiTransport.UNKNOWN to WifiWhy.APP_CALL_LISTED, WifiCallingFacts.callTransport(dump(carrier(" HD wifi"), appCall())))
    }

    @Test fun `two carrier calls on different transports are unknown both on Wi-Fi is Wi-Fi`() {
        assertEquals(WifiTransport.UNKNOWN to WifiWhy.MIXED, WifiCallingFacts.callTransport(dump(carrier(" wifi"), carrier(" HD", "ON_HOLD", 2))))
        assertEquals(WifiTransport.WIFI to WifiWhy.PROP_WIFI, WifiCallingFacts.callTransport(dump(carrier(" wifi"), carrier(" HD wifi", "ON_HOLD", 2))))
    }

    @Test fun `no dump no call a line with no property list or a line in an unknown shape are unknown with their reason`() {
        assertEquals(WifiTransport.UNKNOWN to WifiWhy.TELECOM_UNREAD, WifiCallingFacts.callTransport(null))
        assertEquals(WifiTransport.UNKNOWN to WifiWhy.TELECOM_UNREAD, WifiCallingFacts.callTransport("no section here"))
        assertEquals(WifiTransport.UNKNOWN to WifiWhy.NO_CARRIER_CALL, WifiCallingFacts.callTransport(dump()))
        assertEquals(WifiTransport.UNKNOWN to WifiWhy.NO_CARRIER_CALL, WifiCallingFacts.callTransport(dump(carrier(" wifi", "DISCONNECTED"))))
        assertEquals(WifiTransport.UNKNOWN to WifiWhy.NO_PROPS, WifiCallingFacts.callTransport(dump(carrier(" wifi").replace(Regex(""", prop=\[[^\]]*\]"""), ""))))
        assertEquals(WifiTransport.UNKNOWN to WifiWhy.FORMAT, WifiCallingFacts.callTransport(dump("    [Call id=TC@1, weird")))
    }

    @Test fun `the dump key answers in the shape the app parses and other keys are not this objects`() {
        assertEquals("v1;transport=WIFI;why=PROP_WIFI", WifiCallingFacts.answer(WifiCallingFacts.CALL_KEY, telecomDump = { BoundedResult.Done(dump(carrier(" HD wifi"))) }))
        assertEquals("v1;transport=UNKNOWN;why=TELECOM_UNREAD", WifiCallingFacts.answer(WifiCallingFacts.CALL_KEY, telecomDump = { throw IllegalStateException() }))
        assertEquals("setting=on pref=WIFI_PREFERRED registered=yes", WifiCallingFacts.answer(WifiCallingFacts.SETTING_KEY, setting = { "setting=on pref=WIFI_PREFERRED registered=yes" }))
        assertNull(WifiCallingFacts.answer("voip_owners"))
    }

    @Test fun `the wifi flag does not change how a self-managed call is read`() {
        val calls = (TelecomCalls.parse(dump(carrier(" HD wifi"), appCall())).result as TelecomCalls.Result.Read).calls
        assertEquals(listOf(false to true, true to false), calls.map { it.selfManaged to it.wifi })
    }

    @Test fun `r2 a slow Telecom read is a timeout and a busy slot is busy never no wifi`() {
        assertEquals("v1;transport=UNKNOWN;why=TELECOM_TIMEOUT", WifiCallingFacts.answer(WifiCallingFacts.CALL_KEY, telecomDump = { BoundedResult.TimedOut }))
        assertEquals("v1;transport=UNKNOWN;why=TELECOM_BUSY", WifiCallingFacts.answer(WifiCallingFacts.CALL_KEY, telecomDump = { BoundedResult.Busy }))
        assertEquals("v1;transport=UNKNOWN;why=TELECOM_UNREAD", WifiCallingFacts.answer(WifiCallingFacts.CALL_KEY, telecomDump = { BoundedResult.NoValue }))
    }

    @Test fun `r2 a mobile answer names the carrier calls property words as a closed set`() {
        assertEquals(
            "v1;transport=MOBILE;why=NO_PROP_WIFI;props=HD,CROSS_SIM,NEW_WORD",
            WifiCallingFacts.answer(WifiCallingFacts.CALL_KEY, telecomDump = { BoundedResult.Done(dump(carrier(" HD xsim 0541234567"), carrier(" HD", "DISCONNECTED", 3))) }),
        )
        assertEquals("v1;transport=WIFI;why=PROP_WIFI", WifiCallingFacts.answer(WifiCallingFacts.CALL_KEY, telecomDump = { BoundedResult.Done(dump(carrier(" HD wifi"))) }))
        assertEquals("v1;transport=MOBILE;why=NO_PROP_WIFI", WifiCallingFacts.answer(WifiCallingFacts.CALL_KEY, telecomDump = { BoundedResult.Done(dump(carrier(""))) }))
    }
}
