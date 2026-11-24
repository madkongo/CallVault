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

    @Before
    fun setUp() {
        context.getSharedPreferences("cv_adb_write_block", Context.MODE_PRIVATE).edit().clear().commit()
        JoinToggleMarker(context).clear()
        JoinToggleMarker(context).releaseHold()
        AdbSettingsFault.set(context, true)
        AdbSettingsWriter.forgetLogThinningForTest()
        BoundedCall.forgetForTest()
        AdbShell.unmarkOwnWirelessDebuggingWrite()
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
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { Settings.Global.getInt(cr, "adb_wifi_enabled", 0).toString() }
        every { recorder.setDebuggingSetting(any(), any()) } answers {
            recorderWrites += firstArg<String>() to secondArg<String>()
            if (recorderAnswer == "ok") Settings.Global.putInt(cr, firstArg<String>(), secondArg<String>().toInt())
            recorderAnswer
        }
        RecorderConnection.forceClear("test setup")
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear("test teardown")
        AdbSettingsFault.set(context, false)
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
        JoinToggleMarker(context).clear()
    }

    private fun recorderUp() { RecorderConnection.onBinderReceived(recorder) }
    private fun wd() = Settings.Global.getInt(cr, "adb_wifi_enabled", -1)
    private fun notification(id: Int) = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(id)
    private fun marker() = JoinToggleMarker(context)
    private fun freshMarker(priorOurs: Boolean) = assertTrue(marker().begin(priorEnabledByUs = priorOurs))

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
    fun `recovery that cannot read the switch writes nothing and asks the user to check`() {
        freshMarker(priorOurs = true) // no recorder: the redacted app read and no shell read say nothing
        val line = AdbShell.recoverInterruptedJoinToggle(context)
        assertTrue(recorderWrites.isEmpty())
        assertEquals(0, wd())
        assertNotNull("check, never turn on", notification(4739))
        assertFalse(marker().isPending())
        assertNotNull(line)
    }

    @Test
    fun `recovery whose read got no answer decides nothing and keeps the marker for the next tick`() {
        freshMarker(priorOurs = true)
        recorderUp()
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } throws android.os.DeadObjectException()
        val line = AdbShell.recoverInterruptedJoinToggle(context)
        assertNull(line)
        assertTrue(recorderWrites.isEmpty())
        assertTrue(marker().isPending())
        assertNull(notification(4739))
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
}
