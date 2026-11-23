/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Audit #10 (C99 mesh roam): a switch-off near a Wi-Fi link change is Android's; one with none stays the user's. */
class WifiLinkChangeTrackerTest {

    @Test
    fun `a link change just before the switch-off is the evidence`() {
        val t = WifiLinkChangeTracker().apply { note(100_000L, "onLinkPropertiesChanged") }
        val e = t.evidenceFor(offAtMs = 100_800L)
        assertNotNull(e)
        assertEquals("onLinkPropertiesChanged", e!!.kind)
        assertEquals(800L, e.msBeforeOff)
    }

    @Test
    fun `a link change just after the switch-off is the evidence too`() {
        val t = WifiLinkChangeTracker().apply { note(101_500L, "onAvailable") }
        assertEquals(-1_500L, t.evidenceFor(offAtMs = 100_000L)!!.msBeforeOff)
    }

    @Test
    fun `a link change older than the window is no evidence`() {
        val t = WifiLinkChangeTracker().apply { note(100_000L, "onLost") }
        assertNull(t.evidenceFor(offAtMs = 100_000L + WifiLinkChangeTracker.LINK_CHANGE_WINDOW_MS + 1))
    }

    @Test
    fun `no link change at all leaves the switch-off the user's`() {
        assertNull(WifiLinkChangeTracker().evidenceFor(offAtMs = 100_000L))
    }

    @Test
    fun `a capabilities callback with the same identity is not a link change`() {
        val t = WifiLinkChangeTracker()
        t.noteIdentity(1_000L, "net1|aa:bb")
        t.noteIdentity(2_000L, "net1|aa:bb")
        assertNull(t.evidenceFor(offAtMs = 2_100L))
    }

    @Test
    fun `a capabilities callback with a new access point is a link change`() {
        val t = WifiLinkChangeTracker()
        t.noteIdentity(1_000L, "net1|aa:bb")
        t.noteIdentity(50_000L, "net1|cc:dd")
        assertNotNull(t.evidenceFor(offAtMs = 50_400L))
    }

    @Test
    fun `an unreadable identity never counts as a change`() {
        val t = WifiLinkChangeTracker()
        t.noteIdentity(1_000L, "net1|")
        t.noteIdentity(50_000L, null)
        assertNull(t.evidenceFor(offAtMs = 50_100L))
    }

    @Test
    fun `the settled verdict blames Android for a switch-off near a link change even when Wi-Fi never dropped and the identity reads the same`() {
        val e = LinkChangeEvidence("onLinkPropertiesChanged", 300L)
        assertEquals(
            WirelessDebuggingSettledVerdict.ANDROID_LINK_CHANGED,
            WirelessDebuggingSettledVerdict.of("net1|", "net1|", WifiState.CONNECTED, wifiLostInWindow = false, linkChange = e),
        )
    }

    @Test
    fun `the settled verdict stays the user's with no link change`() {
        assertEquals(
            WirelessDebuggingSettledVerdict.USER,
            WirelessDebuggingSettledVerdict.of("net1|", "net1|", WifiState.CONNECTED, wifiLostInWindow = false, linkChange = null),
        )
    }

    private val svc: String = listOf(
        "src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
        "app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
    ).map(::File).first { it.exists() }.readText()

    @Test
    fun `the network callback feeds the tracker and the settle step reads it and logs the evidence`() {
        val cb = svc.substring(svc.indexOf("private val wifiJoinCallback"), svc.indexOf("private val relaunchAfterWifiJoin"))
        listOf("onLinkPropertiesChanged", "onLost", "onAvailable", "onCapabilitiesChanged").forEach {
            assertTrue("callback $it", cb.contains("override fun $it("))
        }
        assertTrue(cb.contains("linkChanges.note("))
        val settle = svc.substring(svc.indexOf("private val settleWirelessDebuggingOffCause = Runnable {"))
        assertTrue(settle.take(3000).contains("linkChanges.evidenceFor(pendingOffAtMs)"))
        assertTrue(settle.take(3000).contains("linkChange = "))
    }
}
