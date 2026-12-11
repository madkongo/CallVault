/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/**
 * Review of the #143 + #407 merge: the Wi-Fi-join toggle's writes and its crash recovery go through [AdbSettingsWriter] like
 * every other write of Wireless debugging, and its reads through [WirelessDebuggingReading]. The debug fault makes the app's
 * own `Settings.Global.put*` throw what Android 17 QPR3 does and redacts the app's read; the recorder is a mock whose
 * shell writes land in the real setting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JoinToggleWriterWiringTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver
    private lateinit var recorder: IRecorderService
    private val recorderWrites = mutableListOf<Pair<String, String>>()
    private var recorderAnswer = "ok"
    private var recorderWriteLands = true

    @Before
    fun setUp() {
        context.getSharedPreferences("cv_adb_write_block", Context.MODE_PRIVATE).edit().clear().commit()
        JoinToggleMarker(context).clear()
        JoinToggleMarker(context).releaseHold()
        AdbSettingsFault.set(context, true)
        AdbSettingsWriter.forgetLogThinningForTest()
        BoundedCall.forgetForTest()
        com.baba.callvault.integrations.adb.WdLedger.current().resetForNewBoot()
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
        shadowOf(context as android.app.Application).grantPermissions(
            android.Manifest.permission.WRITE_SECURE_SETTINGS, android.Manifest.permission.POST_NOTIFICATIONS,
        )
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setWirelessDebuggingEnabledByUs(false)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(false)
        recorderWrites.clear()
        recorderAnswer = "ok"
        recorderWriteLands = true
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { Settings.Global.getInt(cr, "adb_wifi_enabled", 0).toString() }
        every { recorder.setDebuggingSetting(any(), any()) } answers {
            recorderWrites += firstArg<String>() to secondArg<String>()
            if (recorderAnswer == "ok" && recorderWriteLands) Settings.Global.putInt(cr, firstArg<String>(), secondArg<String>().toInt())
            recorderAnswer
        }
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(context, false)
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
        JoinToggleMarker(context).clear()
    }

    private fun recorderUp() { RecorderConnection.onBinderReceived(recorder) }
    private fun wd() = Settings.Global.getInt(cr, "adb_wifi_enabled", -1)
    private fun notification(id: Int) = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(id)
    private fun marker() = JoinToggleMarker(context)
    private fun freshMarker(priorOurs: Boolean) = assertTrue(marker().begin(priorEnabledByUs = priorOurs))

    // ---- #420: a refusal seen by the recovery arms the latch like the toggle's own path ----

    @Test
    fun `recovery whose write reads off again afterwards reports Android's refusal once and clears the marker`() {
        freshMarker(priorOurs = true)
        recorderUp()
        recorderWriteLands = false // the write is accepted, Android puts it straight back off
        var refused = 0
        val line = AdbShell.recoverInterruptedJoinToggle(context, onAndroidRefused = { refused++ })
        assertEquals(1, refused)
        assertFalse("marker cleared, no loop", marker().isPending())
        assertTrue(line, line!!.contains("reads OFF again"))
    }

    @Test
    fun `recovery that reads on after the write does not report a refusal`() {
        freshMarker(priorOurs = true)
        recorderUp()
        var refused = 0
        AdbShell.recoverInterruptedJoinToggle(context, onAndroidRefused = { refused++ })
        assertEquals(1, wd())
        assertEquals(0, refused)
    }

    // ---- recovery of a toggle that was cut short ----

    @Test
    fun `recovery switches it back on through the recorder where the app's own write is refused`() {
        freshMarker(priorOurs = true)
        recorderUp()
        val line = AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
        assertEquals(1, wd())
        assertFalse("marker cleared", marker().isPending())
        assertTrue("ownership put back", AppPreferences(context).wasWirelessDebuggingEnabledByUs())
        assertNotNull(line)
    }

    @Test
    fun `recovery that no route can finish tells the user, keeps the marker, and leaves nothing claimed`() {
        freshMarker(priorOurs = false)
        recorderUp()
        recorderAnswer = "failed: nope" // the shell route fails; the app's own write is refused on this build
        val line = AdbShell.recoverInterruptedJoinToggle(context)
        assertNotNull("the user is asked to switch it on", notification(4739))
        assertTrue("will be tried again", marker().isPending())
        assertTrue(line, line!!.contains("could not be switched back on"))
        assertEquals(0, wd())
    }

    @Test
    fun `recovery that cannot read the switch writes nothing, asks the user to check, and keeps the marker`() {
        freshMarker(priorOurs = true) // no recorder: the redacted app read and no shell read say nothing
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue(recorderWrites.isEmpty())
        assertEquals(0, wd())
        assertNotNull("check, never turn on", notification(4739))
        assertTrue("kept: the switch may still be off by our hand", marker().isPending())
    }

    @Test
    fun `an unreadable recovery that later reads off with no change seen switches it on`() {
        freshMarker(priorOurs = true)
        AdbShell.recoverInterruptedJoinToggle(context) // unreadable
        recorderUp() // readable now: the shell says off
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(1, wd())
        assertFalse(marker().isPending())
        assertTrue(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
    }

    @Test
    fun `an unreadable recovery that saw a change meanwhile leaves the switch as it is`() {
        assertTrue(marker().begin(priorEnabledByUs = true, nowMs = System.currentTimeMillis() - 60_000L))
        AdbShell.recoverInterruptedJoinToggle(context) // unreadable
        WirelessDebuggingReading.onChangeWithoutReading(context, WdState.UNKNOWN) // somebody changed it, nothing could read which way
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue("the user acted: nothing written", recorderWrites.isEmpty())
        assertEquals(0, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `recovery restores through the app's own write first when the recorder and the shell both fail`() {
        AdbSettingsFault.set(context, false)
        freshMarker(priorOurs = true)
        recorderUp()
        recorderAnswer = "failed: nope"
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(1, wd())
        assertTrue("app first: the recorder was never asked", recorderWrites.isEmpty())
        assertFalse(marker().isPending())
    }

    @Test
    fun `a call that begins during the toggle does not keep the user's switch off`() {
        AdbSettingsFault.set(context, false)
        recorderUp()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val call = shadowOf(context.getSystemService(TelephonyManager::class.java))
        val result = AdbShell.toggleWirelessDebuggingForJoin(context, mayWriteNow = { true }, callUp = { call.setCallState(TelephonyManager.CALL_STATE_OFFHOOK); false })
        assertEquals(1, wd())
        assertTrue(recorderWrites.isEmpty())
        assertFalse(marker().isPending())
        assertEquals(AdbShell.JoinToggle.ON_AFTER_TOGGLE, result)
    }

    @Test
    fun `a call during the toggle with the app's write refused keeps a fresh marker and finishes after the call`() {
        AdbSettingsFault.set(context, false)
        recorderUp()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val call = shadowOf(context.getSystemService(TelephonyManager::class.java))
        val result = AdbShell.toggleWirelessDebuggingForJoin(context, mayWriteNow = { true }, callUp = {
            call.setCallState(TelephonyManager.CALL_STATE_OFFHOOK); AdbSettingsFault.set(context, true); false
        })
        assertEquals(AdbShell.JoinToggle.WRITE_FAILED, result)
        assertEquals(0, wd())
        assertTrue(recorderWrites.isEmpty())
        assertTrue(marker().isPending())
        call.setCallState(TelephonyManager.CALL_STATE_IDLE)
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
        assertEquals(1, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `recovery whose read got no answer decides nothing and keeps the marker for the next tick`() {
        freshMarker(priorOurs = true)
        recorderUp()
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } throws android.os.DeadObjectException()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue(recorderWrites.isEmpty())
        assertTrue(marker().isPending())
        assertNull(notification(4739))
    }

    @Test
    fun `a no-answer read during a long call renews the marker too`() {
        assertTrue(marker().begin(priorEnabledByUs = true, nowMs = System.currentTimeMillis() - 4 * 60_000L))
        recorderUp()
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } throws android.os.DeadObjectException()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue(marker().isPending())
        assertTrue(marker().ageMs(System.currentTimeMillis())!! < 60_000L)
    }

    @Test
    fun `recovery during a call writes nothing and keeps the marker fresh so a long call cannot make it stale`() {
        assertTrue(marker().begin(priorEnabledByUs = true, nowMs = System.currentTimeMillis() - 4 * 60_000L))
        recorderUp()
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_OFFHOOK)
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue(recorderWrites.isEmpty())
        assertTrue(marker().isPending())
        val age = marker().ageMs(System.currentTimeMillis())!!
        assertTrue("renewed, age=$age", age < 60_000L)
    }

    // ---- the toggle itself ----

    @Test
    fun `a toggle on a build that refuses the app's own write changes nothing and leaves no marker`() {
        recorderUp()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val result = AdbShell.toggleWirelessDebuggingForJoin(context, mayWriteNow = { true })
        assertEquals(AdbShell.JoinToggle.WRITE_FAILED, result)
        assertEquals("never switched off by us", 1, wd())
        assertTrue(recorderWrites.isEmpty()) // the off half is app-only: a shell connection dies with adbd
        assertFalse(marker().isPending())
        assertNull(notification(4739))
    }

    @Test
    fun `the on half goes through the recorder when the off half worked and the build then refuses the app's write`() {
        recorderUp()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AdbSettingsFault.set(context, false)
        // The fault is switched on between the two halves, from the wait's own poll.
        val result = AdbShell.toggleWirelessDebuggingForJoin(context, mayWriteNow = { true }, callUp = { AdbSettingsFault.set(context, true); true })
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
        assertEquals(1, wd())
        assertEquals(AdbShell.JoinToggle.ON_AFTER_TOGGLE, result)
        assertFalse(marker().isPending())
    }

    @Test
    fun `the read back after a toggle is the shell's, not the redacted read of the app`() {
        recorderUp()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AdbSettingsFault.set(context, false)
        // The app's read stays 0 (redacted) while the shell says the switch is on.
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } returns "1"
        every { recorder.setDebuggingSetting(any(), any()) } answers { recorderWrites += firstArg<String>() to secondArg<String>(); "ok" }
        val result = AdbShell.toggleWirelessDebuggingForJoin(context, mayWriteNow = { true }, callUp = { AdbSettingsFault.set(context, true); true })
        assertEquals("a redacted 0 is not Android putting it back off", AdbShell.JoinToggle.ON_AFTER_TOGGLE, result)
    }

    // ---- round 3 ----

    private fun oldMarker(priorOurs: Boolean = true) = assertTrue(marker().begin(priorEnabledByUs = priorOurs, nowMs = System.currentTimeMillis() - 60_000L))

    @Test
    fun `a user change during a no-answer stretch is never undone by a later write`() {
        oldMarker()
        recorderUp()
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } throws android.os.DeadObjectException()
        AdbShell.recoverInterruptedJoinToggle(context) // no answer: kept, unreadable
        WirelessDebuggingReading.onChangeWithoutReading(context, WdState.NO_INFO) // somebody changed it, nothing could read which way
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { Settings.Global.getInt(cr, "adb_wifi_enabled", 0).toString() }
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue("the user acted: nothing written", recorderWrites.isEmpty())
        assertEquals(0, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `a user change between the end of the flight and the first recovery tick is never undone either`() {
        oldMarker()
        WirelessDebuggingReading.onChangeWithoutReading(context, WdState.UNKNOWN) // the gap: no tick has run yet
        AdbShell.recoverInterruptedJoinToggle(context) // unreadable now
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context) // readable off
        assertTrue(recorderWrites.isEmpty())
        assertEquals(0, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `a recovery tick outside the flight waits for a call to end instead of writing through it`() {
        AdbSettingsFault.set(context, false)
        assertTrue(marker().begin(priorEnabledByUs = true, nowMs = System.currentTimeMillis() - 4 * 60_000L))
        recorderUp()
        val call = shadowOf(context.getSystemService(TelephonyManager::class.java))
        call.setCallState(TelephonyManager.CALL_STATE_OFFHOOK)
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals("nothing written during the call", 0, wd())
        assertTrue(recorderWrites.isEmpty())
        assertTrue(marker().isPending())
        assertTrue("renewed", marker().ageMs(System.currentTimeMillis())!! < 60_000L)
        call.setCallState(TelephonyManager.CALL_STATE_IDLE)
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(1, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `a user who switches it off during the toggle's wait is not switched on again`() {
        AdbSettingsFault.set(context, false)
        recorderUp()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val result = AdbShell.toggleWirelessDebuggingForJoin(context, mayWriteNow = { true }, callUp = { AppPreferences(context).setWirelessDebuggingTurnedOffByUser(true); false })
        assertEquals(AdbShell.JoinToggle.WRITE_FAILED, result)
        assertEquals("left as the user has it", 0, wd())
        assertTrue(recorderWrites.isEmpty())
        assertFalse(marker().isPending())
    }

    @Test
    fun `an unreadable stretch of any length keeps renewing the marker`() {
        val start = System.currentTimeMillis() - 7 * 60 * 60_000L
        assertTrue(marker().begin(priorEnabledByUs = true, nowMs = start))
        assertTrue(marker().renew(System.currentTimeMillis() - 4 * 60_000L))
        AdbShell.recoverInterruptedJoinToggle(context) // unreadable
        assertTrue(marker().isPending())
        assertTrue("renewed, not let go silently", marker().ageMs(System.currentTimeMillis())!! < 60_000L)
    }

    @Test
    fun `the fallback aborts without writing when the user has switched it off`() {
        oldMarker()
        recorderUp()
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(true)
        assertEquals(AdbShell.RestoreEnd.USER_OFF, AdbShell.restoreOnFallback(context, marker()))
        assertTrue(recorderWrites.isEmpty())
        assertFalse(marker().isPending())
    }

    @Test
    fun `after the fallback's confirmed write the flight is over even while the lock is busy, so a later off is the user's`() {
        assertTrue(marker().begin(priorEnabledByUs = true)) // in flight
        val lock = AdbShell.reviveLockForTest()
        val taken = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var holder: Thread? = null
        every { recorder.setDebuggingSetting(any(), any()) } answers {
            Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
            holder = Thread { lock.withLockOrElse(onBusy = { }) { taken.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) } }.also { it.start() }
            taken.await(5, java.util.concurrent.TimeUnit.SECONDS)
            "ok"
        }
        recorderUp()
        assertEquals(AdbShell.RestoreEnd.ON, AdbShell.restoreOnFallback(context, marker()))
        release.countDown(); holder?.join()
        assertTrue("bookkeeping waits for the lock", marker().isPending())
        assertFalse("but an off now is the user's", marker().inFlight(System.currentTimeMillis()))
    }

    // ---- round 4 ----

    @Test
    fun `an unreadable change seen by the live process is the user's even if the recorder answers before any tick`() {
        oldMarker()
        WirelessDebuggingReading.onChangeWithoutReading(context, WdState.UNKNOWN) // before the first tick: not yet found unreadable
        recorderUp() // the recorder is back and reads off
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue("never switched on against the user", recorderWrites.isEmpty())
        assertEquals(0, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `after a process death the first readable look still puts back a toggle that was cut short, even with a watch gap`() {
        oldMarker()
        WirelessDebuggingReading.onWatchersRegistered(context) // the earlier watch
        assertTrue("a gap: the earlier watch never stopped", WirelessDebuggingReading.onWatchersRegistered(context))
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
        assertEquals(1, wd())
    }

    @Test
    fun `a watch gap on an unreadable marker leaves the switch alone`() {
        oldMarker()
        AdbShell.recoverInterruptedJoinToggle(context) // unreadable
        WirelessDebuggingReading.onWatchersRegistered(context)
        WirelessDebuggingReading.onWatchersRegistered(context) // gap
        recorderUp()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue(recorderWrites.isEmpty())
        assertFalse(marker().isPending())
    }

    @Test
    fun `the check notification is posted once per state, so a swipe is not undone at the next tick`() {
        oldMarker()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertNotNull(notification(4739))
        context.getSystemService(NotificationManager::class.java).cancel(4739)
        AdbShell.recoverInterruptedJoinToggle(context)
        assertNull("not asked again for the same state", notification(4739))
    }

    // ---- round 5 ----

    private fun setTransport(transport: Int) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val sh = shadowOf(cm)
        @Suppress("DEPRECATION") cm.allNetworks.forEach { sh.removeNetwork(it) }
        val net = org.robolectric.shadows.ShadowNetwork.newInstance(100 + transport)
        val type = if (transport == NetworkCapabilities.TRANSPORT_WIFI) ConnectivityManager.TYPE_WIFI else ConnectivityManager.TYPE_MOBILE
        val info = org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, type, 0, true, android.net.NetworkInfo.State.CONNECTED,
        )
        sh.addNetwork(net, info)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(transport)
        sh.setNetworkCapabilities(net, caps)
    }
    private fun noWifi() = setTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    private fun onWifi() = setTransport(NetworkCapabilities.TRANSPORT_WIFI)

    @Test
    fun `recovery without Wi-Fi writes nothing and keeps the marker fresh, then restores when Wi-Fi is back`() {
        AdbSettingsFault.set(context, false)
        assertTrue(marker().begin(priorEnabledByUs = true, nowMs = System.currentTimeMillis() - 4 * 60_000L))
        recorderUp()
        noWifi()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals("nothing written without Wi-Fi", 0, wd())
        assertTrue(recorderWrites.isEmpty())
        assertTrue(marker().isPending())
        assertTrue("renewed like a call wait", marker().ageMs(System.currentTimeMillis())!! < 60_000L)
        onWifi()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(1, wd())
        assertFalse(marker().isPending())
    }

    @Test
    fun `Wi-Fi lost during the toggle's own wait is not written through either`() {
        AdbSettingsFault.set(context, false)
        recorderUp()
        onWifi()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val result = AdbShell.toggleWirelessDebuggingForJoin(context, mayWriteNow = { true }, callUp = { noWifi(); false })
        assertEquals(AdbShell.JoinToggle.WRITE_FAILED, result)
        assertEquals(0, wd())
        assertTrue(recorderWrites.isEmpty())
        assertTrue(marker().isPending())
        onWifi()
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(1, wd())
    }

    @Test
    fun `a restore that holds says so from the read-back`() {
        assertTrue(marker().begin(priorEnabledByUs = true, nowMs = System.currentTimeMillis() - 60_000L))
        recorderUp()
        val line = AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(1, wd())
        assertTrue(line!!, line.contains("reads on"))
    }

    @Test
    fun `a restore that Android reverted is reported as reverted, once, and never written again`() {
        assertTrue(marker().begin(priorEnabledByUs = true, nowMs = System.currentTimeMillis() - 60_000L))
        recorderUp()
        // The recorder says ok, and the setting stays 0: Android put it straight back.
        every { recorder.setDebuggingSetting(any(), any()) } answers { recorderWrites += firstArg<String>() to secondArg<String>(); "ok" }
        val line = AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals(1, recorderWrites.size)
        assertTrue(line!!, line.contains("reads OFF again"))
        assertFalse(marker().isPending())
        AdbShell.recoverInterruptedJoinToggle(context)
        assertEquals("no loop of writes", 1, recorderWrites.size)
    }

    @Test
    fun `a recovery that writes nothing is not called repaired`() {
        AdbSettingsFault.set(context, false)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1) // somebody switched it on: only ownership is put back
        freshMarker(priorOurs = true)
        val line = AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue(recorderWrites.isEmpty())
        assertTrue(line!!, !line.contains("was repaired") && line.contains("nothing written"))
    }
}
