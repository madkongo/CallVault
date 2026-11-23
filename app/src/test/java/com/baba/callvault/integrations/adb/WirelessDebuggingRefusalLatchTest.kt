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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Audit #14 (C130): a refusal of Wireless debugging is terminal until the network changes or the user acts. */
class WirelessDebuggingRefusalLatchTest {

    @Test
    fun `nothing latched blocks nothing`() {
        assertFalse(WirelessDebuggingRefusalLatch().blocks("net1|aa", 0))
    }

    @Test
    fun `a refusal blocks further attempts on the same network`() {
        val l = WirelessDebuggingRefusalLatch().apply { onRefused("net1|aa", 3) }
        assertTrue(l.blocks("net1|aa", 3))
    }

    @Test
    fun `a new network or access point ends it`() {
        val l = WirelessDebuggingRefusalLatch().apply { onRefused("net1|aa", 3) }
        assertFalse(l.blocks("net2|aa", 3))
        assertFalse(l.blocks("net1|cc", 3))
    }

    @Test
    fun `a link change ends it even when the identity is unreadable`() {
        val l = WirelessDebuggingRefusalLatch().apply { onRefused(null, 3) }
        assertTrue(l.blocks(null, 3))
        assertFalse(l.blocks(null, 4))
    }

    @Test
    fun `the user acting clears it`() {
        val l = WirelessDebuggingRefusalLatch().apply { onRefused("net1|aa", 3) }
        assertTrue(l.clear())
        assertFalse(l.blocks("net1|aa", 3))
        assertFalse(l.clear())
    }

    @Test
    fun `the link tracker counts each change`() {
        val t = WifiLinkChangeTracker()
        assertEquals(0L, t.generation)
        t.note(1_000L, "onAvailable")
        t.note(2_000L, "onLinkPropertiesChanged")
        assertEquals(2L, t.generation)
        t.noteIdentity(3_000L, "a|1")
        t.noteIdentity(4_000L, "a|1")
        assertEquals(2L, t.generation)
        t.noteIdentity(5_000L, "a|2")
        assertEquals(3L, t.generation)
    }

    @Test
    fun `only an explicit 0 read back is a refusal, an unreadable setting is not`() {
        assertTrue(WirelessDebuggingRefusal.isRefusal(0))
        assertFalse(WirelessDebuggingRefusal.isRefusal(1))
        assertFalse("Android 17 hides the setting", WirelessDebuggingRefusal.isRefusal(null))
    }

    @Test
    fun `the latch is one per process so the connect paths can end it`() {
        WirelessDebuggingRefusalLatch.shared.onRefused("n", 1)
        assertTrue(WirelessDebuggingRefusalLatch.shared.clear())
    }

    @Test
    fun `a user's button, an approval, a connection and a live recorder end it, and a latched relaunch still runs switch-free`() {
        val shell = src("integrations/adb/AdbShell.kt")
        val enable = shell.substring(shell.indexOf("fun enableWirelessDebugging(context: Context)"), shell.indexOf("private fun enableGate"))
        assertTrue(enable.contains("WirelessDebuggingRefusalLatch.shared.clear()"))
        val approve = shell.substring(shell.indexOf("fun approveCurrentNetworkIfWanted"), shell.indexOf("private fun approveNetworkViaRecorder"))
        assertTrue(approve.contains("WirelessDebuggingRefusalLatch.shared.clear()"))
        assertTrue(shell.contains("WirelessDebuggingRefusal.isRefusal("))
        val svc = src("services/recording/DaemonKeepAliveService.kt")
        val rewarm = svc.substring(svc.indexOf("private fun maybeRewarm("), svc.indexOf("private fun probeOpenPort"))
        assertTrue("a latched relaunch must not be skipped", !rewarm.contains("Android refused Wireless debugging on this network; waiting"))
        assertTrue(rewarm.contains("val switchFree = viaOpenPort || latchedNoWrite"))
        assertTrue(rewarm.contains("if (ok) refusalLatch.clear()") || rewarm.contains("refusalLatch.clear()"))
        val tick = svc.substring(svc.indexOf("private val watchdog = object : Runnable"), svc.indexOf("Raises and takes down the loud"))
        assertTrue(tick.contains("refusalLatch.clear()"))
    }

    private fun src(rel: String) = listOf("src/main/java/com/baba/callvault/$rel", "app/src/main/java/com/baba/callvault/$rel")
        .map(::File).first { it.exists() }.readText()

    @Test
    fun `the connect path records the typed refusal and the keep-alive latches it, stands down on it and releases it`() {
        val shell = src("integrations/adb/AdbShell.kt")
        val refusedAt = shell.indexOf("return BaseConnect.WIRELESS_DEBUGGING_REFUSED")
        assertTrue(shell.substring(refusedAt - 400, refusedAt).contains("noteWirelessDebuggingRefused"))
        val svc = src("services/recording/DaemonKeepAliveService.kt")
        assertTrue(svc.contains("refusalLatch.onRefused("))
        val rewarm = svc.substring(svc.indexOf("private fun maybeRewarm("), svc.indexOf("private fun probeOpenPort"))
        assertTrue(rewarm.contains("refusalLatch.blocks("))
        // The user switching the switch on by hand, and any network change, release it.
        val observer = svc.substring(svc.indexOf("private val wirelessDebuggingObserver"), svc.indexOf("private val wdUserFlagTracker"))
        assertTrue(observer.contains("refusalLatch.clear()"))
    }
}
