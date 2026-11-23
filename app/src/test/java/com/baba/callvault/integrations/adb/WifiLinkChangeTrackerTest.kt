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

/** Audit #10 / #14: only REAL Wi-Fi network changes count as evidence; link refreshes only matter when addresses or routes differ. */
class WifiLinkChangeTrackerTest {

    @Test
    fun `a real change up to a second before the switch-off is the evidence`() {
        val t = WifiLinkChangeTracker().apply { note(100_000L, "onLost") }
        val e = t.evidenceFor(offAtMs = 100_800L)
        assertNotNull(e)
        assertEquals("onLost", e!!.kind)
        assertEquals(800L, e.msBeforeOff)
        assertNotNull(t.evidenceFor(offAtMs = 100_000L + LinkChangeAttribution.REAL_CHANGE_WINDOW_MS))
    }

    @Test
    fun `a change after the switch-off or more than a second before it is no evidence`() {
        val t = WifiLinkChangeTracker().apply { note(100_000L, "onLost") }
        assertNull(t.evidenceFor(offAtMs = 100_000L + LinkChangeAttribution.REAL_CHANGE_WINDOW_MS + 1))
        assertNull(t.evidenceFor(offAtMs = 99_000L))
    }

    @Test
    fun `no change at all leaves the switch-off the user's`() {
        assertNull(WifiLinkChangeTracker().evidenceFor(offAtMs = 100_000L))
    }

    @Test
    fun `an IP, DNS or IPv6 refresh is never evidence, even when it changes addresses`() {
        val t = WifiLinkChangeTracker()
        t.noteLinkProperties(1_000L, "10.0.0.2|gw1")
        t.noteLinkProperties(50_000L, "10.0.0.7|gw1")
        assertNull(t.evidenceFor(offAtMs = 50_100L))
    }

    @Test
    fun `a link refresh with the same addresses and routes does not move the generation`() {
        val t = WifiLinkChangeTracker()
        t.noteLinkProperties(1_000L, "10.0.0.2|gw1")
        val g = t.generation
        t.noteLinkProperties(9_000L, "10.0.0.2|gw1")
        assertEquals(g, t.generation)
        t.noteLinkProperties(10_000L, "10.0.0.9|gw1")
        assertEquals(g + 1, t.generation)
    }

    @Test
    fun `callbacks right after registration are only the baseline`() {
        val t = WifiLinkChangeTracker().apply { startWatching(0L) }
        t.note(500L, "onAvailable")
        t.noteLinkProperties(600L, "a")
        t.noteIdentity(700L, "net|aa")
        assertEquals(0L, t.generation)
        assertNull(t.evidenceFor(offAtMs = 800L))
        t.note(WifiLinkChangeTracker.INITIAL_CALLBACKS_MS + 1_000L, "onLost")
        assertEquals(1L, t.generation)
    }

    @Test
    fun `a capabilities callback with the same identity is not a change, a new access point is`() {
        val t = WifiLinkChangeTracker()
        t.noteIdentity(1_000L, "net1|aa:bb")
        t.noteIdentity(2_000L, "net1|aa:bb")
        assertNull(t.evidenceFor(offAtMs = 2_100L))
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
    fun `the tracker counts each real change`() {
        val t = WifiLinkChangeTracker()
        t.note(1_000L, "onAvailable")
        t.note(2_000L, "onLost")
        assertEquals(2L, t.generation)
    }

    @Test
    fun `the callbacks feed the tracker with signatures, not every refresh`() {
        val svc = listOf("src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt", "app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt")
            .map(::File).first { it.exists() }.readText()
        val cb = svc.substring(svc.indexOf("private val wifiJoinCallback"), svc.indexOf("private val relaunchAfterWifiJoin"))
        assertTrue(cb.contains("linkChanges.noteLinkProperties("))
        assertTrue(svc.contains("linkChanges.startWatching("))
        assertTrue(!cb.contains("note(SystemClock.elapsedRealtime(), \"onLinkPropertiesChanged\")"))
    }
}
