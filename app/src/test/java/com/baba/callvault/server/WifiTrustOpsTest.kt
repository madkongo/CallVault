/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #554: the recorder's stateless ops - disableProven (HIGH-1), the adbd guard (CRITICAL-1), allow's read-back and cap. */
class WifiTrustOpsTest {

    private class FakeShell : WifiTrustOps.Shell {
        var id: WifiIdentity? = WifiIdentity("\"Home\"", "aa:bb:cc:dd:ee:01")
        var dumps = ArrayDeque<String?>()
        var lastDump: String? = "ADB MANAGER STATE\n  keystore=<keyStore/>\n"
        var wd: Int? = 0
        var usb: String? = "1"
        val props = mutableMapOf("init.svc.adbd" to "running", "persist.adb.tls_server.enable" to "0")
        var port: Int? = 0
        var shape: Int? = 2
        val allowed = mutableListOf<TrustEntry>()
        val slept = mutableListOf<Long>()
        var tcp = true
        override fun identity() = id
        override fun adbDump(): String? = (if (dumps.isEmpty()) lastDump else dumps.removeFirst()).also { lastDump = it }
        override fun scan(): String? = null
        override fun saved(): String? = null
        override fun wdSetting() = wd
        override fun adbEnabled() = usb
        override fun prop(key: String) = props[key]
        override fun wirelessPort() = port
        override fun apiShape() = shape
        override fun allow(entry: TrustEntry, always: Boolean): Boolean { allowed += entry; return true }
        override fun sleep(ms: Long) { slept += ms }
        override fun adbdListensOnTcp() = tcp
    }

    private fun trustedDump(vararg bssids: String) = "ADB MANAGER STATE\n  keystore=<keyStore>" + bssids.joinToString("") { "<wifiAP bssid=\"$it\"/>" } + "</keyStore>\n"

    @Test
    fun `disableProven needs the TLS property at 0 AND the wireless port at 0`() {
        val shell = FakeShell()
        val ops = WifiTrustOps(shell)
        assertEquals(true, ops.disableProven())
        shell.props["persist.adb.tls_server.enable"] = "1"
        assertEquals("the property alone still on", false, ops.disableProven())
        shell.props["persist.adb.tls_server.enable"] = "0"
        shell.port = 37001
        assertEquals("the port still served: DISABLE has not run", false, ops.disableProven())
        shell.port = null
        shell.lastDump = "ADB MANAGER STATE\n  adb_wifi={\n    enabled=false\n  }\n"
        assertEquals("17: the dump's enabled=false stands in for the port", true, ops.disableProven())
        shell.lastDump = "nothing"
        assertNull("neither port nor dump: unknown", ops.disableProven())
    }

    @Test
    fun `the guard reads adb_enabled as the shell, adbd running and the loopback listener`() {
        val shell = FakeShell()
        val ops = WifiTrustOps(shell)
        assertEquals(true to null, ops.guard())
        shell.usb = "0"
        assertEquals(false to "NOT_USB_DEBUGGING", ops.guard())
        shell.usb = null
        assertEquals(null to "USB_UNREADABLE", ops.guard())
        shell.usb = "1"
        shell.props["init.svc.adbd"] = "stopped"
        assertEquals(false to "NOT_USB_DEBUGGING", ops.guard())
        shell.props["init.svc.adbd"] = "running"
        shell.tcp = false
        assertEquals(false to "NOT_LOOPBACK", ops.guard())
    }

    @Test
    fun `allow reads the keystore back at 500 ms, and again at 1500 ms for what was not seen`() {
        val shell = FakeShell()
        shell.dumps = ArrayDeque(listOf(trustedDump(), trustedDump("aa:bb:cc:dd:ee:01")))
        val reply = WifiTrustOps(shell).allow(listOf("aa:bb:cc:dd:ee:01/" + WifiTrustWire.hex("\"Home\"")))
        assertEquals(listOf<Boolean?>(true), reply.verified)
        assertEquals(listOf(500L, 1000L), shell.slept)
    }

    @Test
    fun `allow is capped at 8 and an undecodable entry is not called`() {
        val shell = FakeShell()
        val entries = (10..20).map { "aa:bb:cc:dd:ee:$it/" + WifiTrustWire.hex("\"N\"") } + "junk"
        val reply = WifiTrustOps(shell).allow(entries)
        assertEquals(8, shell.allowed.size)
        assertEquals(8, reply.verified.size)
        val bad = WifiTrustOps(FakeShell()).allow(listOf("junk"))
        assertEquals(listOf<Boolean?>(false), bad.verified)
    }

    @Test
    fun `every op is refused while a recording runs`() {
        val ops = WifiTrustOps(FakeShell())
        assertEquals("busy", WifiTrustWire.decodeAllow(ops.handle(WifiTrustWire.OP_ALLOW, arrayOf("x"), busy = { "recording" }))!!.refused)
        assertEquals(null to "busy", WifiTrustWire.decodeVerdict(ops.handle(WifiTrustWire.OP_SNAPSHOT, null, busy = { "recording" })))
    }

    @Test
    fun `snapshot - served from the port, trusted by address, reconnect from the dump`() {
        val shell = FakeShell().apply { lastDump = trustedDump("aa:bb:cc:dd:ee:01"); port = 40001 }
        val snap = WifiTrustWire.decodeSnapshot(WifiTrustOps(shell).handle(WifiTrustWire.OP_SNAPSHOT, null, busy = { null }))!!
        assertEquals(true, snap.trusted)
        assertEquals(true, snap.served)
        assertEquals(false, snap.reconnectMode)
        assertEquals(1, snap.entries)
        assertFalse(snap.nearbyReadable)
        assertTrue(snap.siblings.isEmpty())
    }
}
