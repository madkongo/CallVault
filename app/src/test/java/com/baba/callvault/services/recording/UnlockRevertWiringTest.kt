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
import com.baba.callvault.integrations.adb.AutoBlockerFault
import com.baba.callvault.integrations.adb.FirstUnlock
import com.baba.callvault.integrations.adb.JoinToggleMarker
import com.baba.callvault.integrations.adb.OwnAdbTraffic
import com.baba.callvault.integrations.adb.RecorderWdEvidence
import com.baba.callvault.integrations.adb.ShutdownWindow
import com.baba.callvault.integrations.adb.UnlockReapplyCount
import com.baba.callvault.integrations.adb.UnlockReapplyEvidence
import com.baba.callvault.integrations.adb.UnlockReapplyPolicy
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.integrations.adb.UserWdWish
import com.baba.callvault.integrations.adb.WdActor
import com.baba.callvault.integrations.adb.WdAsking
import com.baba.callvault.integrations.adb.WdLedger
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * BabApps #463 through the real observer of the real keep-alive: our boot-time on, the phone's off right after the first unlock, and the
 * re-apply. The 5 s settle is not waited for: the re-apply Runnable the observer scheduled is run directly (and taken off the watch thread).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnlockRevertWiringTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val cr get() = app.contentResolver
    private lateinit var recorder: IRecorderService
    private var wire: String? = LAUNCHER
    private var wdDump = "0"
    private val originalCheck = FirstUnlock.unlockedCheck
    private val originalPoster = WdAsking.poster
    private val originalUsage = UnlockReapplyEvidence.usageLook
    private var asked = 0
    private var onWrites = 0

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_adb_write_block", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("cv_auto_blocker", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ShutdownWindow.close(app)
        WdAsking.poster = { _, _ -> asked++; true }
        RecorderWdEvidence.forgetForTest()
        OwnAdbTraffic.forgetForTest()
        WdLedger.forgetForTest()
        WdLedger.attach(app)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AdbSettingsFault.set(app, true) // redacted as on QPR3: the shell's read is the truth
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        Settings.Global.putInt(cr, "boot_count", 5)
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { wdDump }
        every { recorder.wdEvidence(any()) } answers { wire }
        every { recorder.setDebuggingSetting("adb_wifi_enabled", any()) } answers {
            if (secondArg<String>() == "1") onWrites++
            wdDump = secondArg(); Settings.Global.putInt(cr, "adb_wifi_enabled", secondArg<String>().toInt()); "ok"
        }
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        RecorderConnection.onBinderReceived(recorder)
        AdbShell.userOffPending.clear()
        JoinToggleMarker(app).clear()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        val settingsActivity = ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "com.android.settings"; name = "Settings" } }
        shadowOf(app.packageManager).addResolveInfoForIntent(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS), settingsActivity)
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS) // the enable gate needs the grant, as on a set-up phone
        FirstUnlock.unlockedCheck = { true }
        FirstUnlock.onBootCompleted(app)
        UnlockReapplyCount.forgetForTest(app)
        UnlockReapplyEvidence.usageLook = { _, _ -> UnlockReapplyEvidence.Usage.NO_ACCESS }
    }

    @After
    fun tearDown() {
        made.forEach { (field(it, "wdWatch") as WdWatchThread).stop() }
        made.clear()
        WdAsking.poster = originalPoster
        FirstUnlock.unlockedCheck = originalCheck
        FirstUnlock.forgetForTest()
        UnlockReapplyEvidence.usageLook = originalUsage
        UnlockReapplyCount.forgetForTest(app)
        ShutdownWindow.close(app)
        AutoBlockerFault.set(app, null)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        AdbShell.userOffPending.clear()
    }

    private companion object {
        const val LAUNCHER = "v2;adbmgr=none;conn=none;cmd=none;proc=none;shizuku=none;focus=pkg:com.some.launcher"
        const val SETTINGS = "v2;adbmgr=none;conn=none;cmd=none;proc=none;shizuku=none;focus=pkg:com.android.settings"
    }

    private val ledger get() = WdLedger.of(app)
    private fun events() = UsbDebuggingEvents.readForReport(app).orEmpty()

    /** Every service made here: its watch thread is stopped after the test, so nothing it queued runs inside a later test. */
    private val made = mutableListOf<DaemonKeepAliveService>()

    private fun service() = Robolectric.buildService(DaemonKeepAliveService::class.java).get().also { made += it }

    private fun field(o: Any, name: String): Any = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o)

    private fun handle(s: DaemonKeepAliveService) {
        DaemonKeepAliveService::class.java.getDeclaredMethod("handleWirelessDebuggingChange").apply { isAccessible = true }.invoke(s)
    }

    private fun switchTo(on: Boolean, s: DaemonKeepAliveService) { wdDump = if (on) "1" else "0"; handle(s) }

    /** The re-apply the observer scheduled, run now and taken off the watch thread so the 5 s timer can never run it a second time. */
    private fun runReapply(s: DaemonKeepAliveService) {
        val reapply = field(field(s, "wdChangeHandler"), "unlockReapply") as WdUnlockReapply
        (field(s, "wdWatch") as WdWatchThread).removeCallbacks(reapply)
        reapply.run()
    }

    /** The question the no-evidence path scheduled after its settle, run now and taken off the watch thread. */
    private fun runAsk(s: DaemonKeepAliveService) {
        val reapply = field(field(s, "wdChangeHandler"), "unlockReapply") as WdUnlockReapply
        (field(s, "wdWatch") as WdWatchThread).removeCallbacks(reapply.askAfterSettle)
        reapply.askAfterSettle.run()
    }

    /** Our boot-time restore: an on of ours, seen by the observer. */
    private fun ourOn(s: DaemonKeepAliveService) {
        AdbShell.markOwnWirelessDebuggingWrite(1)
        switchTo(true, s)
    }

    @Test
    fun `the phone's revert of our on after the first unlock is Android's and is put back`() {
        val s = service()
        ourOn(s)
        assertEquals(WdActor.OURS, ledger.lastChange?.by)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(18))
        wire = LAUNCHER
        switchTo(false, s)
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
        assertEquals(UnlockReapplyPolicy.LEDGER_EVIDENCE, ledger.lastChange?.evidence)
        assertEquals("the wish never moves", UserWdWish.NONE, ledger.wish)
        assertTrue(events(), events().contains("unlock revert: putting Wireless debugging back in 5 s"))
        runReapply(s)
        assertEquals(events(), 1, Settings.Global.getInt(cr, "adb_wifi_enabled"))
        assertTrue(events(), events().contains("unlock revert: re-apply 1 of 1: write ok=true"))
    }

    @Test
    fun `the user's own off after the unlock is theirs and is never put back`() {
        val s = service()
        ourOn(s)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(18))
        wire = SETTINGS
        switchTo(false, s)
        assertEquals(WdActor.USER, ledger.lastChange?.by)
        assertFalse(events().contains("unlock revert: putting Wireless debugging back"))
        runReapply(s) // even if it ran, nothing stands for it
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `a guard standing at the re-apply leaves it off and says why`() {
        val s = service()
        ourOn(s)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(18))
        wire = LAUNCHER
        switchTo(false, s)
        AutoBlockerFault.set(app, AutoBlockerFault.ON)
        runReapply(s)
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
        assertTrue(events(), events().contains("unlock revert: not putting Wireless debugging back: AUTO_BLOCKER"))
    }

    @Test
    fun `one revert gets one re-apply, and a second off after it stays off and asks the user`() {
        val s = service()
        ourOn(s)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        wire = LAUNCHER
        switchTo(false, s)
        assertEquals(UnlockReapplyPolicy.LEDGER_EVIDENCE, ledger.lastChange?.evidence)
        runReapply(s)
        assertEquals(1, onWrites)
        switchTo(true, s) // the observer sees our re-applied on
        assertEquals(WdActor.OURS, ledger.lastChange?.by)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        switchTo(false, s)
        assertEquals("not asked before the settle", UserWdWish.NONE, ledger.wish)
        runAsk(s)
        assertEquals("taken as the user's: asked to confirm", UserWdWish.ASKING, ledger.wish)
        assertEquals("asked once", 1, asked)
        assertTrue(events(), events().contains("REVERTED_AGAIN; not put back, asking the user (one tap turns it back on)"))
        assertFalse("nothing scheduled again", events().contains("re-apply 2 of"))
        runReapply(s) // even if something ran it, the one re-apply is spent
        assertEquals("one re-apply only", 1, onWrites)
    }

    // --- Round 2 ---

    /** Our boot-time on, the unlock revert with the probe saying nobody was at Settings, and our one re-apply. */
    private fun reapplied(s: DaemonKeepAliveService) {
        ourOn(s)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        wire = LAUNCHER
        switchTo(false, s)
        runReapply(s)
        assertEquals(1, onWrites)
        switchTo(true, s)
        assertEquals(WdActor.OURS, ledger.lastChange?.by)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
    }

    private fun noWifi() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val cell = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(cell).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        cm.allNetworks.forEach { shadowOf(cm).setNetworkCapabilities(it, cell) }
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, cell)
        assertEquals(com.baba.callvault.integrations.adb.WifiState.NOT_CONNECTED, com.baba.callvault.integrations.adb.WifiState.of(app))
    }

    @Test
    fun `after the re-apply a Wi-Fi drop takes its normal path, Android's, the wish unchanged, the restore may switch it on again`() {
        val s = service()
        reapplied(s)
        noWifi()
        switchTo(false, s)
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertEquals("not asked", 0, asked)
        assertTrue("the restore rules may switch it on when Wi-Fi returns", WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `after the re-apply a shutdown off takes its normal path`() {
        val s = service()
        reapplied(s)
        ShutdownWindow.open(app)
        switchTo(false, s)
        assertEquals("off, ANDROID_SHUTDOWN", ledger.lastChange?.evidence)
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertEquals(0, asked)
    }

    @Test
    fun `after the re-apply an Auto Blocker off takes its normal path`() {
        val s = service()
        reapplied(s)
        AutoBlockerFault.set(app, AutoBlockerFault.ON)
        switchTo(false, s)
        assertEquals("off, ANDROID_AUTO_BLOCKER", ledger.lastChange?.evidence)
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertEquals(0, asked)
    }

    @Test
    fun `after the re-apply an unexplained off is said, goes through the settle and asks`() {
        val s = service()
        reapplied(s)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(70)) // past the unlock window: nothing explains it
        wire = LAUNCHER
        switchTo(false, s)
        assertEquals("off, UNKNOWN", ledger.lastChange?.evidence)
        assertTrue(events(), events().contains("and nothing explains it, after our one re-apply of this boot; not put back"))
        // Taken off the watch thread first, as runReapply does: left queued, a later clock advance would run it a second time.
        (field(s, "wdOffSettler") as Runnable).let { settler -> (field(s, "wdWatch") as WdWatchThread).removeCallbacks(settler); settler.run() }
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertEquals(1, onWrites)
    }

    private fun revertWithSilentProbe(s: DaemonKeepAliveService) {
        ourOn(s)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(18))
        wire = null // the recorder cannot answer: the probe is silent
        switchTo(false, s)
    }

    @Test
    fun `a silent probe with clean usage events is positive evidence, re-applied`() {
        UnlockReapplyEvidence.usageLook = { _, _ -> UnlockReapplyEvidence.Usage.CLEAN }
        val s = service()
        revertWithSilentProbe(s)
        assertTrue(events(), events().contains("unlock revert: evidence: USAGE_CLEAN (CLEAN)"))
        runReapply(s)
        assertEquals(1, onWrites)
    }

    @Test
    fun `a silent probe with Settings resumed asks the user and writes nothing`() {
        UnlockReapplyEvidence.usageLook = { _, _ -> UnlockReapplyEvidence.Usage.USER_SEEN }
        val s = service()
        revertWithSilentProbe(s)
        runAsk(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertEquals(1, asked)
        runReapply(s)
        assertEquals(0, onWrites)
    }

    @Test
    fun `no evidence at all asks the user with the one-tap notice and writes nothing`() {
        val s = service()
        revertWithSilentProbe(s)
        assertTrue(events(), events().contains("unlock revert: evidence: NONE"))
        assertEquals("the question waits the settle", UserWdWish.NONE, ledger.wish)
        runAsk(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertEquals("the question with its Turn on button went up", 1, asked)
        runReapply(s)
        assertEquals(0, onWrites)
    }

    @Test
    fun `the one re-apply is counted per boot, so a recreated keep-alive does not get a second one`() {
        reapplied(service())
        val second = service() // the keep-alive recreated in the same boot
        ourOn(second)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        switchTo(false, second)
        runReapply(second)
        runAsk(second)
        assertEquals(1, onWrites)
        assertEquals(UserWdWish.ASKING, ledger.wish)
    }

    @Test
    fun `no evidence, then Wi-Fi reported gone inside the settle, is not asked about (round 3, L1)`() {
        val s = service()
        revertWithSilentProbe(s)
        noWifi()
        runAsk(s)
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertEquals(0, asked)
        assertTrue(events(), events().contains("not asking the user after the settle: WIFI_GONE"))
    }
}
