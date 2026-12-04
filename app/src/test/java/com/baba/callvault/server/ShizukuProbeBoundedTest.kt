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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #505 limits (L1): [ShizukuBackend.probe] pinged the server on the CALLER's thread before its bounded identity read, so on a hung
 * server (kill -STOP) the auto-blocker check, the revival sample and the origin sample stalled for as long as it hung. The ping now runs
 * inside the bounded read. A server that does not answer in time is "does not answer" (answers=false, with the words), never a stall.
 */
class ShizukuProbeBoundedTest {

    @Test
    fun `a hung server ends the probe at its bound and says it does not answer`() {
        val hung = ShizukuIdentityProbe(50L) { Thread.sleep(3_000); "uid=2000 version=13" }
        val began = System.nanoTime()

        val probe = ShizukuBackend.probeFrom(hung)

        assertTrue("the probe waited for the hung server", (System.nanoTime() - began) / 1_000_000L < 2_000L)
        assertTrue("a hung server is unknown, never gone: it still counts as there", probe.answers)
        assertTrue(probe.hung)
        assertTrue(probe.identity, probe.identity.contains("no answer within"))
    }

    @Test
    fun `a ping that finds no server reads as no server`() {
        val none = ShizukuIdentityProbe(500L) { ShizukuBackend.NO_SERVER }
        assertEquals(com.baba.callvault.integrations.adb.ShizukuProbe(false, "no server"), ShizukuBackend.probeFrom(none))
    }

    @Test
    fun `an answering server reports its identity`() {
        val up = ShizukuIdentityProbe(500L) { "uid=2000 version=13" }
        assertEquals(com.baba.callvault.integrations.adb.ShizukuProbe(true, "uid=2000 version=13"), ShizukuBackend.probeFrom(up))
    }

    @Test
    fun `a probe still busy with an earlier hung read is unknown, not gone`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val started = java.util.concurrent.CountDownLatch(1)
        // The hung read ignores the timeout's interrupt (a binder call does): the worker is provably still in flight for the second probe.
        val hung = ShizukuIdentityProbe(20L) {
            started.countDown()
            var released = false
            while (!released) { try { gate.await(); released = true } catch (_: InterruptedException) { } }
            "uid=0 version=13"
        }
        ShizukuBackend.probeFrom(hung) // times out, the worker is still hung
        assertTrue("the first read must be running before the second probe", started.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val second = try { ShizukuBackend.probeFrom(hung) } finally { gate.countDown() }

        assertTrue(second.answers)
        assertTrue(second.hung)
        assertTrue(second.identity, second.identity.contains("busy"))
    }

    @Test
    fun `an identity that throws after the ping answered still counts as an answering server`() {
        val broken = ShizukuIdentityProbe(500L) { throw IllegalStateException("binder gone") }
        val probe = ShizukuBackend.probeFrom(broken)
        assertTrue(probe.answers)
        assertTrue(probe.identity, probe.identity.startsWith("identity unreadable"))
    }

    @Test
    fun `a hung probe keeps the adbd revival's Shizuku veto, a missing server lifts it`() {
        fun revival(probe: com.baba.callvault.integrations.adb.ShizukuProbe) = com.baba.callvault.integrations.adb.AdbdRevivalWiring.decide(
            com.baba.callvault.integrations.adb.RevivalReads(
                adbdRaw = "stopped", usbOn = false, usbSource = "test", wirelessDebuggingOn = false,
                wifi = com.baba.callvault.integrations.adb.WifiState.CONNECTED, hasGrant = true, callerMayEnable = true,
                userTurnedWirelessDebuggingOff = false, shizuku = probe, mode = com.baba.callvault.data.PrivilegedMode.STANDALONE,
                streak = com.baba.callvault.integrations.adb.AdbdStoppedStreak(1, 0),
            ),
        ).decision.revival
        val hung = ShizukuBackend.probeFrom(ShizukuIdentityProbe(30L) { Thread.sleep(2_000); "uid=2000 version=13" })
        val none = ShizukuBackend.probeFrom(ShizukuIdentityProbe(500L) { ShizukuBackend.NO_SERVER })

        assertEquals(com.baba.callvault.integrations.adb.AdbdRevival.NOTHING, revival(hung))
        assertEquals(com.baba.callvault.integrations.adb.AdbdRevival.ENABLE_WIRELESS_DEBUGGING, revival(none))
    }

    @Test
    fun `the keep-alive's Auto Blocker signal reads a hung probe as the server answering`() {
        val src = java.io.File("src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt").readText()
        assertTrue(src.contains("ShizukuBackend.probe().answers"))
        assertTrue(ShizukuBackend.probeFrom(ShizukuIdentityProbe(30L) { Thread.sleep(2_000); "x" }).answers)
    }
}
