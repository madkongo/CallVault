/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbSettingsFault
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.JoinToggleMarker
import com.baba.callvault.integrations.adb.RecorderWdEvidence
import com.baba.callvault.integrations.adb.ShutdownWindow
import com.baba.callvault.integrations.adb.UserWdWish
import com.baba.callvault.integrations.adb.WdActor
import com.baba.callvault.integrations.adb.WdLedger
import com.baba.callvault.integrations.adb.WdRetroLook
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.integrations.adb.WirelessDebuggingRefusalLatch
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * G04-A (BabApps #434): the real observer and the real settle step of the real keep-alive, with a recorder that answers the evidence probes.
 * "The user" needs positive evidence; an off nothing explains is asked about and written against nobody; another tool's flip (Shizuku's boot
 * flip) is neither the user's nor ours and never moves what the user wants.
 *
 * What the recorder answers here is a fixture: the real strings are measured on the OP9 in step D1, which is not part of this test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdAttributionWiringTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val cr get() = app.contentResolver
    private lateinit var recorder: IRecorderService
    private var wire: String? = "v1;adbmgr=none;tls=none;proc=none;shizuku=none;focus=pkg:com.some.launcher"
    private var wdDump = "0"

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_adb_write_block", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ShutdownWindow.close(app)
        RecorderWdEvidence.forgetForTest()
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AdbSettingsFault.set(app, true) // redacted as on QPR3: the shell's read is the truth
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        Settings.Global.putInt(cr, "boot_count", 5)
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { wdDump }
        every { recorder.wdEvidence(any()) } answers { wire }
        RecorderConnection.forceClear("test setup")
        RecorderConnection.onBinderReceived(recorder)
        AdbShell.userOffPending.clear()
        JoinToggleMarker(app).clear()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        val settingsActivity = ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "com.android.settings"; name = "Settings" } }
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS), settingsActivity)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear("test teardown")
        AdbSettingsFault.set(app, false)
        ShutdownWindow.close(app)
        AdbShell.userOffPending.clear()
    }

    private val ledger get() = WdLedger.of(app)

    private fun service() = Robolectric.buildService(DaemonKeepAliveService::class.java).get()

    private fun handle(service: DaemonKeepAliveService) {
        DaemonKeepAliveService::class.java.getDeclaredMethod("handleWirelessDebuggingChange").apply { isAccessible = true }.invoke(service)
    }

    private fun settle(service: DaemonKeepAliveService) {
        val settler = DaemonKeepAliveService::class.java.getDeclaredField("wdOffSettler").apply { isAccessible = true }.get(service) as Runnable
        settler.run()
    }

    private fun switchTo(on: Boolean, service: DaemonKeepAliveService) {
        wdDump = if (on) "1" else "0"
        handle(service)
    }

    @Test
    fun `an off nothing explains writes nothing, holds nothing and asks the user once`() {
        val s = service()
        wire = "v1;adbmgr=none;tls=none;proc=none;shizuku=none;focus=pkg:com.some.launcher"
        handle(s)
        assertTrue("held while it settles: nothing is written", AdbShell.userOffPending.isPending())
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertTrue("until the user answers, nothing switches it on", AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
        assertTrue("the question went up", ledger.askedForCurrent)
        assertEquals("nothing was written by anyone", 0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
        assertFalse(AdbShell.userOffPending.isPending())
    }

    @Test
    fun `an off with the user in front of Settings is the user's and is not asked about`() {
        val s = service()
        wire = "v1;adbmgr=none;tls=none;proc=none;shizuku=none;focus=pkg:com.android.settings"
        handle(s)
        settle(s)
        assertEquals(UserWdWish.WANTS_OFF, ledger.wish)
        assertFalse(ledger.askedForCurrent)
        assertEquals(WdActor.USER, ledger.lastChange?.by)
    }

    @Test
    fun `a mesh roam is Android's and never the user's, the wish is untouched`() {
        val s = service()
        wire = "v1;adbmgr=net;tls=none;proc=none;shizuku=none;focus=pkg:com.android.settings"
        handle(s)
        assertFalse("no verdict is waiting", AdbShell.userOffPending.isPending())
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
        assertFalse(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
    }

    @Test
    fun `an off the shutdown broadcast explains after it was seen is Android's at the settle step`() {
        val s = service()
        wire = "v1;adbmgr=none;tls=none;proc=none;shizuku=none;focus=pkg:com.android.settings"
        handle(s)                       // the off is seen first
        ShutdownWindow.open(app)        // then the broadcast arrives (it can come after the observer)
        settle(s)
        assertEquals("not held against the user", UserWdWish.NONE, ledger.wish)
        assertTrue("the restore rules may switch it on again", WirelessDebuggingReading.userStateProven(app))
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
    }

    @Test
    fun `Shizuku's boot flip on and off is a third party's, the user's wish never moves`() {
        ledger.setWish(UserWdWish.WANTS_ON, "the user had it on")
        val s = service()
        wire = "v1;adbmgr=none;tls=foreign;proc=foreign;shizuku=changed;focus=na"
        switchTo(true, s)
        assertEquals(WdActor.THIRD_PARTY, ledger.onOwner)
        assertFalse("another tool's on is never ours to switch off", ledger.weOwnCurrentOn)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        wire = "v1;adbmgr=none;tls=none;proc=none;shizuku=none;focus=na" // by now only the pairing of on and off says whose it was
        switchTo(false, s)
        assertEquals(WdActor.THIRD_PARTY, ledger.lastChange?.by)
        assertFalse("no verdict waits", AdbShell.userOffPending.isPending())
        assertEquals(UserWdWish.WANTS_ON, ledger.wish)
        assertFalse(ledger.askedForCurrent)
    }

    @Test
    fun `another tool's on does not clear what the user wanted, nor a refusal`() {
        ledger.setWish(UserWdWish.WANTS_OFF, "the user switched it off")
        WirelessDebuggingRefusalLatch.shared.onRefused("net|aa", 1)
        val s = service()
        wire = "v1;adbmgr=none;tls=foreign;proc=none;shizuku=none;focus=na"
        switchTo(true, s)
        assertEquals(UserWdWish.WANTS_OFF, ledger.wish)
        assertTrue(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
        assertTrue(WirelessDebuggingRefusalLatch.shared.isLatched)
        WirelessDebuggingRefusalLatch.shared.clear()
    }

    @Test
    fun `an on nobody explains is unknown, it clears nothing and is never ours`() {
        ledger.setWish(UserWdWish.WANTS_OFF, "the user switched it off")
        val s = service()
        wire = "v1;adbmgr=none;tls=none;proc=none;shizuku=none;focus=pkg:com.some.launcher"
        switchTo(true, s)
        assertEquals(WdActor.UNKNOWN, ledger.onOwner)
        assertEquals(UserWdWish.WANTS_OFF, ledger.wish)
        assertFalse(ledger.mayReleaseOwnOn)
    }

    @Test
    fun `the user's own on is the user's wish and ends a question and a refusal`() {
        ledger.setWish(UserWdWish.ASKING, "asked")
        WirelessDebuggingRefusalLatch.shared.onRefused("net|aa", 1)
        val s = service()
        wire = "v1;adbmgr=none;tls=none;proc=none;shizuku=none;focus=pkg:com.android.settings"
        switchTo(true, s)
        assertEquals(UserWdWish.WANTS_ON, ledger.wish)
        assertEquals(WdActor.USER, ledger.onOwner)
        assertFalse(WirelessDebuggingRefusalLatch.shared.isLatched)
    }

    @Test
    fun `an off nothing could look at is held, and the recorder that comes up later settles it without a tap`() {
        RecorderConnection.forceClear("no recorder when the switch went off")
        AdbSettingsFault.set(app, false) // a truthful read needs no recorder
        val s = service()
        handle(s)
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertNull(ledger.wishBeforeAsking.takeIf { it != UserWdWish.NONE })
        // The recorder comes up; the look back finds the network changed at that time.
        wire = "v1;adbmgr=net;tls=none;proc=none;shizuku=none;focus=na"
        RecorderConnection.onBinderReceived(recorder)
        assertTrue(WdRetroLook.run(app))
        assertEquals("not the user's act: back to what it was", UserWdWish.NONE, ledger.wish)
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
    }

    @Test
    fun `an older recorder without the call leaves the change unknown, not no`() {
        every { recorder.wdEvidence(any()) } throws IllegalStateException("old daemon")
        val s = service()
        handle(s)
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
    }
}
