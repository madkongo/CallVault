/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.services.boot.BootDownReason
import com.baba.callvault.services.boot.DeferredBootAlert
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review fix round, LOW items (audit #4, #13, #14). */
class RefusalCaptureTest {
    @Test fun `a refusal noted inside the capture sets the flag, one outside or on another thread does not`() {
        val flag = AtomicBoolean(false)
        RefusalCapture.note()
        assertFalse(flag.get())
        RefusalCapture.around(flag) {
            val t = Thread { RefusalCapture.note() }
            t.start(); t.join()
            assertFalse("another thread's connect is not ours", flag.get())
            RefusalCapture.note()
        }
        assertTrue(flag.get())
        val after = AtomicBoolean(false)
        RefusalCapture.note()
        assertFalse(after.get())
    }

    @Test fun `no NO_WIFI deferral in Shizuku mode`() {
        assertEquals(BootDownReason.OTHER, BootDownReason.of(WifiState.NOT_CONNECTED, shizukuMode = true))
        assertEquals(BootDownReason.NO_WIFI, BootDownReason.of(WifiState.NOT_CONNECTED, shizukuMode = false))
    }

    @Test fun `a held-back boot alert is due exactly once even with two ticks at once`() {
        repeat(200) {
            val d = DeferredBootAlert().apply { defer(0L) }
            val due = AtomicInteger()
            val start = CountDownLatch(1)
            val ts = (1..2).map { Thread { start.await(); if (d.dueOnTick(false, 10_000_000L)) due.incrementAndGet() }.apply { start() } }
            start.countDown(); ts.forEach { it.join() }
            assertEquals(1, due.get())
        }
    }

    private fun src(rel: String) = listOf("src/main/java/com/baba/callvault/$rel", "app/src/main/java/com/baba/callvault/$rel")
        .map(::File).first { it.exists() }.readText()

    @Test fun `the keep-alive receiver is not exported, the confirming look is removed on teardown, and eligibility work is off the main thread`() {
        val svc = src("services/recording/DaemonKeepAliveService.kt")
        val reg = svc.substring(svc.indexOf("ContextCompat.registerReceiver(")).take(700)
        assertTrue(reg.contains("RECEIVER_NOT_EXPORTED"))
        val unreg = svc.substring(svc.indexOf("private fun unregisterAdbWatchers()")).take(1500)
        assertTrue(unreg.contains("removeCallbacks(earlyConfirmRunnable)"))
        val destroy = svc.substring(svc.indexOf("override fun onDestroy()")).take(900)
        assertTrue(destroy.contains("removeCallbacks(earlyConfirmRunnable)") || destroy.contains("unregisterAdbWatchers()"))
        val early = svc.substring(svc.indexOf("private fun requestEarlyAdbdCheck(")).take(900)
        val threadAt = early.indexOf("Thread {")
        assertTrue("isDaemonAlive and the preferences are read inside the thread", threadAt in 0 until early.indexOf("AdbdEarlyCheckPolicy.shouldRun("))
        assertTrue(!svc.contains("wirelessDebuggingRefusedSince"))
        assertTrue(svc.contains("RefusalCapture.around("))
        assertTrue(src("integrations/adb/AdbShell.kt").contains("RefusalCapture.note()"))
        assertTrue(src("services/boot/BootAlertPolicy.kt").contains("AtomicReference"))
        assertTrue(src("services/boot/AdbConnectionService.kt").contains("shizukuMode ="))
    }
}
