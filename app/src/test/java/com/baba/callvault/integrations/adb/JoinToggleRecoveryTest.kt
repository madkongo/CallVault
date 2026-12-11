/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.TrustAllowReply
import com.baba.callvault.server.TrustEntry
import com.baba.callvault.server.TrustSnapshot
import com.baba.callvault.server.WifiTrustWire
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/**
 * BabApps #554 §4 crash table and §7 JoinToggleTest / JoinToggleRecoveryTest: the 143 toggle with the trust step inserted, and
 * the recovery of a toggle or a sync (restoreTo 0) that was cut short. The app's own write works here (no fault); the recorder
 * is a mock answering the `wifiTrust` op, and every call to it is recorded in order with the switch's value at that moment.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JoinToggleRecoveryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver
    private lateinit var recorder: IRecorderService
    private val home = TrustEntry("aa:bb:cc:dd:ee:01", "\"Home\"")
    private val calls = mutableListOf<String>()
    private var current: TrustEntry? = home
    private var served = false
    private var recorderThrows = false
    private var disableProven: Boolean? = true
    private var guardAnswer: Pair<Boolean?, String?> = true to null
    private val ownOneAtAllow = mutableListOf<Boolean>()

    @Before
    fun setUp() {
        JoinToggleMarker(context).clear()
        JoinToggleMarker(context).releaseHold()
        AdbSettingsFault.set(context, false)
        AdbSettingsWriter.forgetLogThinningForTest()
        BoundedCall.forgetForTest()
        WdLedger.current().resetForNewBoot()
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setWirelessDebuggingEnabledByUs(true)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(false)
        calls.clear()
        ownOneAtAllow.clear()
        Settings.Global.putInt(cr, "boot_count", 5)
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.wifiTrust(any(), any()) } answers {
            if (recorderThrows) throw android.os.DeadObjectException()
            val op = firstArg<String>()
            calls += "$op@wd=${wd()}"
            when (op) {
                WifiTrustWire.OP_IDENTITY, WifiTrustWire.OP_SNAPSHOT ->
                    WifiTrustWire.encode(TrustSnapshot(current, false, served, wd(), false, 2, 1, emptyList(), emptyList(), true))
                WifiTrustWire.OP_ALLOW -> {
                    ownOneAtAllow += WdLedger.current().isOwnRecent(1)
                    WifiTrustWire.encodeAllow(TrustAllowReply(listOf(true), null))
                }
                WifiTrustWire.OP_GUARD -> WifiTrustWire.encodeVerdict(guardAnswer.first, guardAnswer.second)
                WifiTrustWire.OP_DISABLE_PROVEN -> WifiTrustWire.encodeVerdict(disableProven ?: (wd() == 0), null)
                else -> WifiTrustWire.encodeVerdict(true, null)
            }
        }
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
        onWifi()
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        JoinToggleMarker(context).clear()
    }

    private fun recorderUp() = RecorderConnection.onBinderReceived(recorder)
    private fun wd() = Settings.Global.getInt(cr, "adb_wifi_enabled", -1)
    private fun marker() = JoinToggleMarker(context)

    private fun onWifi() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val sh = shadowOf(cm)
        @Suppress("DEPRECATION") cm.allNetworks.forEach { sh.removeNetwork(it) }
        val net = org.robolectric.shadows.ShadowNetwork.newInstance(101)
        @Suppress("DEPRECATION")
        val info = org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED,
        )
        sh.addNetwork(net, info)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        sh.setNetworkCapabilities(net, caps)
    }

    // ---- JoinToggleTest: the hook ----

    @Test
    fun `the trust step runs between the toggle's 0 and its 1, and the 1 is written even when the step throws`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val seen = mutableListOf<Int>()
        AdbShell.toggleWirelessDebuggingForJoin(context, mayWriteNow = { true }, trustKey = WifiTrustWire.entry(home), betweenOffAndOn = {
            seen += wd()
            assertEquals("the trust key is in the marker while the switch is off", WifiTrustWire.entry(home), marker().trustKey())
            error("boom")
        })
        assertEquals(listOf(0), seen)
        assertEquals(1, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `mayWriteNow refusing (the guard read again under the lock) writes nothing and the hook never runs`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        var ran = false
        val r = AdbShell.toggleWirelessDebuggingForJoin(context, mayWriteNow = { false }, betweenOffAndOn = { ran = true })
        assertEquals(AdbShell.JoinToggle.VETOED_AT_WRITE, r)
        assertFalse(ran)
        assertEquals(1, wd())
    }

    // ---- JoinToggleRecoveryTest: the crash table ----

    @Test
    fun `crash between the 0 and the 1 on the same network - the trust is added BEFORE the switch is put back`() {
        assertTrue(marker().begin(priorEnabledByUs = true, trustKey = WifiTrustWire.entry(home)))
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals("allow while still 0, then the restore", "allow@wd=0", calls.first { it.startsWith("allow") })
        assertEquals(1, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `crash, then a different network - nothing allowed, the switch is put back`() {
        assertTrue(marker().begin(priorEnabledByUs = true, trustKey = WifiTrustWire.entry(home)))
        current = TrustEntry("11:22:33:44:55:66", "\"Cafe\"")
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue(calls.none { it.startsWith("allow") })
        assertEquals(1, wd())
    }

    @Test
    fun `the recorder not answering waits tick by tick (RECOVERY_WAIT), then after 60 s writes the 1 without the trust (RECOVERY_PROMPT)`() {
        assertTrue(marker().begin(priorEnabledByUs = true, trustKey = WifiTrustWire.entry(home)))
        AdbShell.recoverInterruptedJoinToggle(context) // no recorder at all
        assertEquals("nothing written while waiting", 0, wd())
        assertTrue(marker().isPending())
        SystemClock.sleep(JoinTrustRecovery.RECOVERY_WAIT_MS + 1) // Robolectric's clock moves; the marker was renewed meanwhile
        marker().renew()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals("never left off for the trust", 1, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `the binder dying at the allow step counts as no answer - it waits, nothing is written blind`() {
        assertTrue(marker().begin(priorEnabledByUs = true, trustKey = WifiTrustWire.entry(home)))
        recorderUp()
        recorderThrows = true
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(0, wd())
        assertTrue(marker().isPending())
    }

    @Test
    fun `a sync cut short after its 1 (restoreTo 0) is put back to 0, and the pair is run again while Android still serves it`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        assertTrue(marker().begin(priorEnabledByUs = false, trustKey = WifiTrustWire.entry(home), restoreTo = 0))
        served = true
        disableProven = null // follows the switch: proven once it reads 0
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(0, wd())
        assertFalse(marker().isPending())
        assertFalse("ownership put back as before", AppPreferences(context).wasWirelessDebuggingEnabledByUs())
    }

    @Test
    fun `a sync cut short with the switch already at 0 and nothing served only clears the marker`() {
        assertTrue(marker().begin(priorEnabledByUs = true, restoreTo = 0))
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(0, wd())
        assertFalse(marker().isPending())
    }

    // ---- R5r end to end ----

    @Test
    fun `R5r - approve, then 1, then 0 - ends SYNCED_OFF with the switch at 0 and no marker left`() {
        served = true
        disableProven = null
        recorderUp()
        val r = TrustSync.run(context, home, allowFirst = true, callUp = { false })
        assertEquals(SyncEnd.SYNCED_OFF, r.end)
        assertEquals(0, wd())
        assertFalse(marker().isPending())
        assertEquals("allow@wd=0", calls.first { it.startsWith("allow") })
    }

    @Test
    fun `R5r - a server that does not stop after the 0 is HIDDEN_SERVER`() {
        served = true
        disableProven = false
        recorderUp()
        assertEquals(SyncEnd.HIDDEN_SERVER, TrustSync.run(context, home, allowFirst = false, callUp = { false }).end)
        assertEquals(0, wd())
    }

    @Test
    fun `R5r - nothing served, nothing written`() {
        recorderUp()
        assertEquals(SyncEnd.SYNC_NOT_NEEDED, TrustSync.run(context, home, allowFirst = true, callUp = { false }).end)
        assertEquals(0, wd())
        assertFalse(marker().isPending())
    }

    // ---- Round 2 (review rv-fix-554) ----

    @Test
    fun `M-2 - a reboot ends the recorder wait at once - the 1 is written without the trust`() {
        assertTrue(marker().begin(priorEnabledByUs = true, trustKey = WifiTrustWire.entry(home)))
        AdbShell.recoverInterruptedJoinToggle(context) // no recorder: the wait starts in boot 5
        assertEquals(0, wd())
        Settings.Global.putInt(cr, "boot_count", 6)
        marker().renew()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals("a wait from another boot is over", 1, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `M-3 - a sync marker older than 5 min still puts the switch back to 0`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val old = System.currentTimeMillis() - JoinToggleRecovery.MAX_FRESH_MS - 60_000
        assertTrue(marker().begin(priorEnabledByUs = false, nowMs = old, restoreTo = 0))
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals("the user's off switch is never left on by a stale sync", 0, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `M-3 - with USB debugging off the sync's 0 waits (it could stop adbd), the marker is kept`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        assertTrue(marker().begin(priorEnabledByUs = false, trustKey = WifiTrustWire.entry(home), restoreTo = 0))
        guardAnswer = false to "NOT_USB_DEBUGGING"
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(1, wd())
        assertTrue(marker().isPending())
    }

    @Test
    fun `sf H2 - a pair that fails keeps the marker for the next tick`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        assertTrue(marker().begin(priorEnabledByUs = false, trustKey = WifiTrustWire.entry(home), restoreTo = 0))
        served = true
        disableProven = false // Android's server never stops
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue("an unproven pair is not finished", marker().isPending())
    }

    @Test
    fun `M-6 - R5r respects the enable gate - the user's own off, nothing written`() {
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(true)
        served = true
        recorderUp()
        assertEquals(SyncEnd.ENABLE_GATE, TrustSync.run(context, home, allowFirst = true, callUp = { false }).end)
        assertEquals(0, wd())
        assertTrue(calls.none { it.startsWith("allow") })
    }

    @Test
    fun `M-6 - R5r's allow is marked as our own 1 before it is sent`() {
        served = true
        disableProven = null
        recorderUp()
        TrustSync.run(context, home, allowFirst = true, callUp = { false })
        assertEquals(listOf(true), ownOneAtAllow)
    }

    @Test
    fun `sf M5 - a recorder that does not answer the snapshot is NO_ANSWER, not SYNC_NOT_NEEDED`() {
        recorderUp()
        every { recorder.wifiTrust(WifiTrustWire.OP_SNAPSHOT, any()) } returns null
        assertEquals(SyncEnd.NO_ANSWER, TrustSync.run(context, home, allowFirst = false, callUp = { false }).end)
    }

    @Test
    fun `M-9 - R8 through the real ports - the allow comes only after DISABLE is proven, at 0, marked ours, and the 1 is written`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        served = true
        disableProven = null // follows the switch: proven once it reads 0
        recorderUp()
        TrustJoinPortsReal(context).toggleWithTrust(home)
        val i = calls.indexOfFirst { it.startsWith("allow") }
        assertTrue(calls.toString(), i > 0 && calls.subList(0, i).contains("disableProven@wd=0"))
        assertEquals("allow@wd=0", calls[i])
        assertEquals(listOf(true), ownOneAtAllow)
        assertEquals("the toggle's 1 is always written", 1, wd())
        assertFalse(marker().isPending())
    }
}
