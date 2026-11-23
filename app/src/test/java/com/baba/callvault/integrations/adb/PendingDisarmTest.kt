/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun `running the pending disarm closes the listener once, clears the request and says so`() {
        val store = PendingDisarmStore(app).also { it.set() }
        val log = mutableListOf<String>()
        var disarms = 0
        val done = OfflineRecording.runPendingDisarm(store, callUp = false, optInOn = false, listenerOpen = true, disarm = { disarms++ }, log = { log += it })
        assertEquals(PendingDisarmPolicy.Action.DISARM, done)
        assertEquals(1, disarms)
        assertFalse(store.isPending)
        assertTrue(log.toString(), log.any { it.contains("closing the off-Wi-Fi listener") })
    }

    @Test
    fun `during a call nothing runs and the request stays`() {
        val store = PendingDisarmStore(app).also { it.set() }
        var disarms = 0
        OfflineRecording.runPendingDisarm(store, callUp = true, optInOn = false, listenerOpen = true, disarm = { disarms++ }, log = { })
        assertEquals(0, disarms)
        assertTrue(store.isPending)
        PendingDisarmStore(app).clear()
    }

    @Test
    fun `a failed close keeps the request for the next look`() {
        val store = PendingDisarmStore(app).also { it.set() }
        OfflineRecording.runPendingDisarm(store, callUp = false, optInOn = false, listenerOpen = true, disarm = { throw RuntimeException("x") }, log = { })
        assertTrue(store.isPending)
        PendingDisarmStore(app).clear()
    }

    private val offline: String = listOf(
        "src/main/java/com/baba/callvault/integrations/adb/OfflineRecording.kt",
        "app/src/main/java/com/baba/callvault/integrations/adb/OfflineRecording.kt",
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
        val released = keepAlive.substring(keepAlive.indexOf("SharedStatusNotice.onReleased = {"))
        assertTrue(released.take(1500).contains("runPendingDisarmAsync"))
        val tick = keepAlive.substring(keepAlive.indexOf("private val watchdog = object : Runnable"))
        assertTrue(tick.take(6000).contains("runPendingDisarmAsync"))
    }
}
