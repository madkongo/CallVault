/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.guards.GuardKit
import com.baba.callvault.utils.safelog.SafeLine
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Audit #15 (UI-2): switching off-Wi-Fi recording off during a call closes the listener when the call ends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PendingDisarmTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun decide(pending: Boolean = true, callUp: Boolean = false, optInOn: Boolean = false, listenerOpen: Boolean = true) =
        PendingDisarmPolicy.decide(pending, callUp, optInOn, listenerOpen)

    @Test
    fun `nothing pending does nothing`() {
        assertEquals(PendingDisarmPolicy.Action.NONE, decide(pending = false))
    }

    @Test
    fun `a pending disarm waits while a call is up`() {
        assertEquals(PendingDisarmPolicy.Action.NONE, decide(callUp = true))
    }

    @Test
    fun `a pending disarm runs once no call is up`() {
        assertEquals(PendingDisarmPolicy.Action.DISARM, decide())
    }

    @Test
    fun `switching the setting on again drops the request without touching adbd`() {
        assertEquals(PendingDisarmPolicy.Action.DROP, decide(optInOn = true))
    }

    @Test
    fun `a listener that is already closed is not closed again`() {
        assertEquals(PendingDisarmPolicy.Action.DROP, decide(listenerOpen = false))
    }

    @Test
    fun `the request survives an app restart`() {
        PendingDisarmStore(app).set()
        assertTrue(PendingDisarmStore(app).isPending)
        PendingDisarmStore(app).clear()
        assertFalse(PendingDisarmStore(app).isPending)
    }

    private fun run(
        store: PendingDisarmStore, callUp: Boolean = false, optInOn: Boolean = false, listenerOpen: Boolean = true,
        screenOff: Boolean = true, since: Long? = null,
        disarm: (() -> CallBlock?) -> Boolean = { true }, veto: () -> CallBlock? = { null },
        afterClose: () -> Unit = { }, log: (SafeLine) -> Unit = { },
    ) = OfflineRecording.runPendingDisarm(store, callUp, optInOn, listenerOpen, screenOff, since, disarm, veto, afterClose, log)

    @Test
    fun `running the pending disarm closes the listener once, clears the request, relaunches and says so`() {
        val store = PendingDisarmStore(app).also { it.set() }
        val log = mutableListOf<String>()
        var disarms = 0
        var relaunches = 0
        val done = run(store, disarm = { disarms++; true }, afterClose = { relaunches++ }, log = { log += it.render() })
        assertEquals(PendingDisarmPolicy.Action.DISARM, done)
        assertEquals(1, disarms)
        assertEquals(1, relaunches)
        assertFalse(store.isPending)
        assertTrue(log.toString(), log.any { it.contains("closing the off-Wi-Fi listener") })
    }

    @Test
    fun `during a call nothing runs and the request stays`() {
        val store = PendingDisarmStore(app).also { it.set() }
        var disarms = 0
        run(store, callUp = true, disarm = { disarms++; true })
        assertEquals(0, disarms)
        assertTrue(store.isPending)
        store.clear()
    }

    @Test
    fun `right after a call with the screen on it waits, two minutes later or with the screen off it runs`() {
        assertEquals(PendingDisarmPolicy.Action.NONE, decide2(screenOff = false, since = 30_000L))
        assertEquals(PendingDisarmPolicy.Action.DISARM, decide2(screenOff = false, since = PendingDisarmPolicy.QUIET_AFTER_CALL_MS))
        assertEquals(PendingDisarmPolicy.Action.DISARM, decide2(screenOff = true, since = 1_000L))
        assertEquals("a call end that is not known counts as just now", PendingDisarmPolicy.Action.NONE, decide2(screenOff = false, since = null))
        assertEquals(PendingDisarmPolicy.Action.DISARM, decide2(screenOff = true, since = null))
    }

    private fun decide2(screenOff: Boolean, since: Long?) = PendingDisarmPolicy.decide(true, false, false, true, screenOff, since)

    @Test
    fun `a failed or vetoed close keeps the request and does not relaunch`() {
        val store = PendingDisarmStore(app).also { it.set() }
        var relaunches = 0
        run(store, disarm = { false }, afterClose = { relaunches++ })
        assertTrue(store.isPending)
        assertEquals(0, relaunches)
        run(store, disarm = { throw RuntimeException("x") }, afterClose = { relaunches++ })
        assertTrue(store.isPending)
        assertEquals(0, relaunches)
        store.clear()
    }

    @Test
    fun `the veto is handed to the close so it is asked right before usb is sent`() {
        val store = PendingDisarmStore(app).also { it.set() }
        var asked: (() -> CallBlock?)? = null
        run(store, veto = { CallBlock.CALL_UP }, disarm = { v -> asked = v; v() == null })
        assertEquals(CallBlock.CALL_UP, asked!!.invoke())
        assertTrue("a vetoed close keeps the request", store.isPending)
        store.clear()
    }

    @Test
    fun `two looks at once close the listener once`() {
        val store = PendingDisarmStore(app).also { it.set() }
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var disarms = 0
        val first = Thread { run(store, disarm = { disarms++; inside.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS); true }) }
        first.start()
        assertTrue(inside.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val second = run(store, disarm = { disarms++; true })
        assertEquals(PendingDisarmPolicy.Action.NONE, second)
        release.countDown()
        first.join(5_000)
        assertEquals(1, disarms)
        store.clear()
    }

    private val offline: String = listOf(
        "src/main/java/com/baba/callvault/integrations/adb/OfflineRecording.kt",
        "app/src/main/java/com/baba/callvault/integrations/adb/OfflineRecording.kt",
    ).map(::File).first { it.exists() }.readText()
    private val callBlockReasonSource: String = listOf(
        "src/main/java/com/baba/callvault/integrations/adb/CallBlockReason.kt",
        "app/src/main/java/com/baba/callvault/integrations/adb/CallBlockReason.kt",
    ).map(::File).first { it.exists() }.readText()
    private val keepAlive: String = listOf(
        "src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
        "app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt",
    ).map(::File).first { it.exists() }.readText()

    @Test
    fun `disabling during a call stores the request and enabling does not clear it`() {
        val disable = offline.substring(offline.indexOf("fun disable(context: Context)"), offline.indexOf("internal fun isLeftOpen"))
        assertTrue(disable.contains("PendingDisarmStore(context).set()"))
        val enable = offline.substring(offline.indexOf("fun enable(context: Context)"), offline.indexOf("fun disable(context: Context)"))
        // Off then on again during one call must not lose the close: the opt-in being on makes the policy DROP it later.
        assertTrue(!enable.contains("PendingDisarmStore(context).clear()"))
    }

    @Test
    fun `the keep-alive looks at the request when a call ends and on every tick`() {
        val released = GuardKit.blockFrom(keepAlive, keepAlive.indexOf("SharedStatusNotice.onReleased = {"))
        assertTrue(released.contains("runPendingDisarmAsync"))
        val tick = bodyOf(keepAlive, "private val watchdog = object : Runnable")
        assertTrue("the tick must look at the pending close on every run", tick.contains("OfflineRecording.runPendingDisarmAsync("))
    }

    /**
     * The block that follows [marker], from its first `{` to the matching `}`, counted on the source with comments and string
     * contents blanked ([com.baba.callvault.guards.GuardKit.clean], same offsets), so growth of the block never moves the check
     * out of a fixed window (G07-B gate fix). Comments inside the block are blanked too: a call only mentioned in a comment does not count.
     */
    private fun bodyOf(src: String, marker: String): String {
        val masked = com.baba.callvault.guards.GuardKit.clean(src).masked
        val at = masked.indexOf(marker)
        require(at >= 0) { "marker not found: $marker" }
        val open = masked.indexOf('{', at)
        var depth = 0
        for (i in open until masked.length) {
            when (masked[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return masked.substring(open, i + 1)
            }
        }
        error("unbalanced braces after $marker")
    }

    @Test
    fun `the request is committed, the close is re-checked inside the lease before usb, and enable and the close share one lock`() {
        val store = listOf("src/main/java/com/baba/callvault/integrations/adb/PendingDisarm.kt", "app/src/main/java/com/baba/callvault/integrations/adb/PendingDisarm.kt")
            .map(::File).first { it.exists() }.readText()
        assertTrue(store.contains("putBoolean(KEY, true).commit()"))
        val shell = listOf("src/main/java/com/baba/callvault/integrations/adb/AdbShell.kt", "app/src/main/java/com/baba/callvault/integrations/adb/AdbShell.kt")
            .map(::File).first { it.exists() }.readText()
        val d = shell.substring(shell.indexOf("fun disarmLoopback("))
        val veto = d.indexOf("closeBehindVeto(context, mayProceed)")
        val usb = d.indexOf("openStream(\"usb:\")")
        assertTrue("veto must come before usb: is sent: $veto $usb", veto in 0 until usb)
        assertTrue(offline.contains("transitionLock"))
        val enable = offline.substring(offline.indexOf("fun enable(context: Context)"), offline.indexOf("fun disable(context: Context)"))
        assertTrue(enable.contains("transitionLock"))
        val due = offline.substring(offline.indexOf("fun runPendingDisarmIfDue"))
        assertTrue(due.contains("transitionLock"))
        // G04-D: the reasons moved to CallBlockReason.kt (the same three, plus a failed read); the due path asks it, with the mode last.
        assertTrue(callBlockReasonSource.contains("LocalFallbackLease.shared.active"))
        assertTrue(due.contains("CallBlockReason.now("))
        assertTrue(keepAlive.contains("callJustEnded = true"))
    }

    @Test
    fun `the call end time is persisted with commit and survives a restart`() {
        val store = PendingDisarmStore(app)
        assertNull(store.callEndedAtWallMs)
        store.recordCallEnded(123_456L)
        assertEquals(123_456L, PendingDisarmStore(app).callEndedAtWallMs)
        val src = listOf("src/main/java/com/baba/callvault/integrations/adb/PendingDisarm.kt", "app/src/main/java/com/baba/callvault/integrations/adb/PendingDisarm.kt")
            .map(::File).first { it.exists() }.readText()
        assertTrue(src.contains("putLong(CALL_ENDED_KEY, wallMs).commit()"))
        app.getSharedPreferences("cv_pending_disarm", 0).edit().clear().commit()
    }

    @Test
    fun `disable takes the shared lock, and an unknown call end is recorded as now on the worker thread`() {
        val disable = offline.substring(offline.indexOf("fun disable(context: Context)"), offline.indexOf("internal fun isLeftOpen"))
        assertTrue(disable.contains("transitionLock"))
        val due = offline.substring(offline.indexOf("fun runPendingDisarmIfDue"))
        assertTrue(due.contains("recordCallEnded("))
        assertTrue(!offline.contains("lastCallEndedAtMs"))
    }
}
