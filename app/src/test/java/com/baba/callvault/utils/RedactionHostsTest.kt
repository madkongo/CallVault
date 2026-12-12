/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.RedactionAsserts.assertIdempotent
import com.baba.callvault.utils.RedactionAsserts.assertRedactsWords
import com.baba.callvault.utils.RedactionAsserts.assertSurvives
import com.baba.callvault.utils.RedactionAsserts.both
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B0 step 4, hosts and MAC (design §3.8; security H3, R2-7, R4-2, R5-1): MAC and BSSID, LAN host names, host names
 * by key, and the device serial in a Wireless-debugging mDNS service name.
 */
class RedactionHostsTest {

    @Test
    fun aMacAddressIsHidden() {
        listOf("bssid aa:bb:cc:dd:ee:ff joined", "AA-BB-CC-DD-EE-FF", "mac=0a:1b:2c:3d:4e:5f,").forEach { line ->
            both(line).forEach { out -> assertTrue("$line -> $out", out.contains("[mac]")) }
        }
        assertRedactsWords("bssid aa:bb:cc:dd:ee:ff joined", "aa:bb", "ee:ff")
    }

    @Test
    fun aMaskedBssidAndClockTimesSurvive() {
        assertSurvives("approved access point **:**:**:**:ee:ff")
        assertSurvives("at 12:34:56 and 01:02:03:04")
    }

    @Test
    fun aLanHostNameIsHidden() {
        listOf(
            "Kfir.local", "connect to Kfir.local:5555", "http://Kfir.local:5555", "user@Kfir.local", "ip:Kfir.local",
            "a,Kfir.local", "a;Kfir.lan", "(Kfir.home)", "[Kfir.internal]", "<Kfir.localdomain>", "'Kfir.local'",
            "\"Kfir.local\"", "host=Kfir.local", "Kfir-Phone.home.arpa", "Kfir_PC.fritz.box", "KFIR.LOCAL",
        ).forEach { line -> assertRedactsWords(line, "Kfir", "KFIR") }
        assertRedactsWords("resolved קפיר.local at <ip:private>", "קפיר")
        assertRedactsWords("resolved Galaxy-S23-of-John.lan", "John", "Galaxy")
    }

    @Test
    fun javaNamesWithTheSameWordsSurvive() {
        assertSurvives("com.android.internal.os.ZygoteInit")
        assertSurvives("\tat com.android.internal.os.ZygoteInit.main(ZygoteInit.java:1)")
        assertSurvives("at com.android.internal.telephony.Phone.call(Phone.java:1)")
        assertSurvives("java.util.Locale.getDefault()")
        assertSurvives("x.home.Main y.lan.Thing")
        assertSurvives("service _adb-tls-connect._tcp.local and _adb-tls-pairing._tcp")
        assertSurvives("locale=he-IL local=true")
    }

    @Test
    fun aHostNameByKeyIsHidden() {
        assertEquals(listOf("hostname=[host] next=1", "hostname=[host] next=1"), both("hostname=Kfir-Phone next=1"))
        assertRedactsWords("device_name=Kfir's Galaxy S23", "Kfir", "Galaxy")
        assertRedactsWords("dhcp_hostname=Kfir-PC, lease=3600", "Kfir")
        assertRedactsWords("hostname=\"Kfir Phone\" next=1", "Kfir", "Phone\"")
        both("dhcp_hostname=Kfir-PC, lease=3600").forEach { assertTrue(it, it.endsWith(", lease=3600")) }
    }

    @Test
    fun theSerialInAnMdnsServiceNameIsHidden() {
        val line = "resolved adb-R58M123ABCD-AbCdEf._adb-tls-connect._tcp at port 37000"
        both(line).forEach { out ->
            assertEquals("resolved adb-[id]._adb-tls-connect._tcp at port 37000", out)
        }
        assertRedactsWords("serviceName=adb-RZ8N60ABCDE-vWxYz1", "RZ8N60ABCDE", "vWxYz1")
        assertRedactsWords("found adb-1A2B3C4D-xyz", "1A2B3C4D")
    }

    @Test
    fun hostSamplesAreIdempotent() {
        listOf(
            "aa:bb:cc:dd:ee:ff", "http://Kfir.local:5555", "hostname=Kfir-Phone next=1", "device_name=Kfir's Galaxy S23",
            "adb-R58M123ABCD-AbCdEf._adb-tls-connect._tcp", "com.android.internal.os.ZygoteInit",
        ).forEach { assertIdempotent(it) }
    }

    // ---- round 2 ----

    @Test
    fun everyMdnsServiceNameShapeLosesTheSerial() {
        assertEquals(listOf("found adb-[id] ok", "found adb-[id] ok"), both("found adb-R58M123ABCD ok"))
        assertRedactsWords("found adb-R58M-123ABCD-AbCdEf._adb-tls-connect._tcp", "R58M", "123ABCD", "AbCdEf")
        assertRedactsWords("name=adb-R58M123ABCD:5555", "R58M123ABCD")
        assertSurvives("service _adb-tls-connect._tcp and adb-tls-pairing")
        assertSurvives("adb-[SERIAL]-")
    }

    @Test
    fun everyMacFormIsHidden() {
        listOf("mac 0a1b2c3d4e5f up", "mac 0A1B.2C3D.4E5F up", "mac 0a:1b:2c:3d:4e:5f up", "mac 0A-1B-2C-3D-4E-5F up").forEach { line ->
            both(line).forEach { out -> assertEquals("$line -> $out", "mac [mac] up", out) }
        }
        assertSurvives("version 1a2b.3c4d")
        // Found by the round-2 replay: a UUID's last group is 12 hex, and is not a MAC.
        assertSurvives("work faecc005-90b3-4adb-9809-0a1b2c3d4e5f done")
        assertSurvives("deadbeef01")
    }

    @Test
    fun aQuotedHostValueWithAnEscapedQuoteGoesWhole() {
        assertRedactsWords("device_name=\"Kfir \\\"Big\\\" Phone\" next=1", "Kfir", "Big", "Phone")
        both("device_name=\"Kfir \\\"Big\\\" Phone\" next=1").forEach { assertTrue(it, it.endsWith(" next=1")) }
    }

    @Test
    fun aHostLabelLongerThanSixtyThreeCharactersIsStillHidden() {
        val label = "Kfir" + "x".repeat(80)
        assertRedactsWords("resolved $label.local ok", "Kfir")
    }
}
