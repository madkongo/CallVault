/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.setWish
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
import com.baba.callvault.integrations.adb.OwnAdbTraffic
import com.baba.callvault.integrations.adb.RecorderWdEvidence
import com.baba.callvault.integrations.adb.ShutdownWindow
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.integrations.adb.UserWdWish
import com.baba.callvault.integrations.adb.WdActor
import com.baba.callvault.integrations.adb.WdAsking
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
    private var wire: String? = LAUNCHER
    private var wdDump = "0"
    private var onProbe: () -> Unit = {}

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_adb_write_block", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ShutdownWindow.close(app)
        WdAsking.poster = { _, _ -> true } // Robolectric has no notification permission; the post itself is not what these tests are about
        RecorderWdEvidence.forgetForTest()
        OwnAdbTraffic.forgetForTest()
        WdLedger.forgetForTest()
        WdLedger.attach(app) // another class in the same JVM may have attached its own application: the marks AdbShell reads must be this test's ledger
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AdbSettingsFault.set(app, true) // redacted as on QPR3: the shell's read is the truth
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        Settings.Global.putInt(cr, "boot_count", 5)
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { wdDump }
        every { recorder.wdEvidence(any()) } answers { onProbe(); wire }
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
    }

    @After
    fun tearDown() {
        made.forEach { watchOf(it).stop() }
        made.clear()
        WdAsking.poster = originalPoster
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        ShutdownWindow.close(app)
        AdbShell.userOffPending.clear()
    }

    private val originalPoster = WdAsking.poster
    private val ledger get() = WdLedger.of(app)

    private companion object {
        const val LAUNCHER = "v2;adbmgr=none;conn=none;cmd=none;proc=none;shizuku=none;focus=pkg:com.some.launcher"
        const val SETTINGS = "v2;adbmgr=none;conn=none;cmd=none;proc=none;shizuku=none;focus=pkg:com.android.settings"
        const val ROAM = "v2;adbmgr=net;conn=none;cmd=none;proc=none;shizuku=none;focus=pkg:com.some.launcher"
        const val ROAM_AND_SETTINGS = "v2;adbmgr=net;conn=none;cmd=none;proc=none;shizuku=none;focus=pkg:com.android.settings"
        const val FOREIGN_TOOL = "v2;adbmgr=none;conn=-@100;cmd=none;proc=foreign;shizuku=changed;focus=pkg:com.some.launcher"
    }

    /** Every service made here: its watch thread is stopped after the test, so nothing it queued runs inside a later test. */
    private val made = mutableListOf<DaemonKeepAliveService>()

    private fun service() = Robolectric.buildService(DaemonKeepAliveService::class.java).get().also { made += it }

    private fun watchOf(service: DaemonKeepAliveService) =
        DaemonKeepAliveService::class.java.getDeclaredField("wdWatch").apply { isAccessible = true }.get(service) as WdWatchThread

    private fun handle(service: DaemonKeepAliveService) {
        DaemonKeepAliveService::class.java.getDeclaredMethod("handleWirelessDebuggingChange").apply { isAccessible = true }.invoke(service)
    }

    /**
     * The settle step the off scheduled, run now and taken off the watch thread first. Left queued, the real watch thread would run it a
     * second time as soon as a test advances the clock past the 2.5 s window, concurrently with the test's next steps (a CI flake, 2026-12-11).
     */
    private fun settle(service: DaemonKeepAliveService) {
        val settler = DaemonKeepAliveService::class.java.getDeclaredField("wdOffSettler").apply { isAccessible = true }.get(service) as Runnable
        watchOf(service).removeCallbacks(settler)
        settler.run()
    }

    private fun switchTo(on: Boolean, service: DaemonKeepAliveService) {
        wdDump = if (on) "1" else "0"
        handle(service)
    }

    @Test
    fun `an off nothing explains writes nothing, holds nothing and asks the user once`() {
        val s = service()
        wire = LAUNCHER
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
        wire = SETTINGS
        handle(s)
        settle(s)
        assertEquals(UserWdWish.WANTS_OFF, ledger.wish)
        assertFalse(ledger.askedForCurrent)
        assertEquals(WdActor.USER, ledger.lastChange?.by)
    }

    @Test
    fun `a mesh roam seen in the system log is Android's, the wish is untouched, and no hold is left`() {
        val s = service()
        wire = ROAM
        handle(s)
        assertFalse("the judging hold is dropped for a verdict that does not settle", AdbShell.userOffPending.isPending())
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
        assertFalse(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
    }

    @Test
    fun `a roam with the user in front of Settings is asked about, never settled as Android's`() {
        val s = service()
        wire = ROAM_AND_SETTINGS
        handle(s)
        assertTrue("it settles like any unexplained off", AdbShell.userOffPending.isPending())
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertTrue(ledger.askedForCurrent)
    }

    @Test
    fun `nothing writes the switch while the probe runs`() {
        val s = service()
        var heldDuringProbe = false
        onProbe = { heldDuringProbe = AdbShell.userOffPending.isPending() }
        wire = LAUNCHER
        handle(s)
        assertTrue("the hold starts before the probe", heldDuringProbe)
    }

    @Test
    fun `an off the shutdown broadcast explains after it was seen is Android's at the settle step`() {
        val s = service()
        wire = LAUNCHER
        handle(s)                       // the off is seen first
        ShutdownWindow.open(app)        // then the broadcast arrives (it can come after the observer)
        settle(s)
        assertEquals("not held against the user", UserWdWish.NONE, ledger.wish)
        assertTrue("the restore rules may switch it on again", WirelessDebuggingReading.userStateProven(app))
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
    }

    @Test
    fun `the user seen at Settings and then a shutdown at the settle step is asked about, not overruled`() {
        val s = service()
        wire = SETTINGS
        handle(s)
        ShutdownWindow.open(app)
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertEquals(WdActor.UNKNOWN, ledger.lastChange?.by)
    }

    @Test
    fun `Shizuku's boot flip on and off is a third party's, the user's wish never moves`() {
        ledger.setWish(UserWdWish.WANTS_ON, "the user had it on")
        val s = service()
        wire = FOREIGN_TOOL
        switchTo(true, s)
        assertEquals(WdActor.THIRD_PARTY, ledger.onOwner)
        assertFalse("another tool's on is never ours to switch off", ledger.weOwnCurrentOn)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        wire = LAUNCHER // the probe says nobody was at Settings; the pairing with the tool's on does the rest
        switchTo(false, s)
        assertEquals(WdActor.THIRD_PARTY, ledger.lastChange?.by)
        assertFalse("no verdict waits", AdbShell.userOffPending.isPending())
        assertEquals(UserWdWish.WANTS_ON, ledger.wish)
        assertFalse(ledger.askedForCurrent)
    }

    @Test
    fun `the off after another tool's on is probed even though pairing alone would say third party, and the user at Settings turns it into a question`() {
        val s = service()
        wire = FOREIGN_TOOL
        switchTo(true, s)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        var probed = false
        onProbe = { probed = true }
        wire = SETTINGS
        switchTo(false, s)
        assertTrue("the pairing is never the only fact", probed)
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
    }

    @Test
    fun `an off long after another tool's on is not paired with it`() {
        val s = service()
        wire = FOREIGN_TOOL
        switchTo(true, s)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        wire = LAUNCHER
        switchTo(false, s)
        assertEquals("only the 15 s window pairs", WdActor.UNKNOWN, ledger.lastChange?.by)
    }

    @Test
    fun `another tool's on does not clear what the user wanted, nor a refusal`() {
        ledger.setWish(UserWdWish.WANTS_OFF, "the user switched it off")
        WirelessDebuggingRefusalLatch.shared.onRefused("net|aa", 1)
        val s = service()
        wire = FOREIGN_TOOL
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
        wire = LAUNCHER
        switchTo(true, s)
        assertEquals(WdActor.UNKNOWN, ledger.onOwner)
        assertEquals(UserWdWish.WANTS_OFF, ledger.wish)
        assertFalse(ledger.mayReleaseOwnOn)
    }

    @Test
    fun `an on nobody explains ends the question, back to what the wish was, and withdraws it`() {
        ledger.setWish(UserWdWish.ASKING, "an unknown off")
        val s = service()
        wire = LAUNCHER
        switchTo(true, s)
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertTrue(UsbDebuggingEvents.readForReport(app).orEmpty().contains("question about who switched it off is withdrawn"))
    }

    @Test
    fun `another tool's on does not end the question`() {
        ledger.setWish(UserWdWish.ASKING, "an unknown off")
        val s = service()
        wire = FOREIGN_TOOL
        switchTo(true, s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
    }

    @Test
    fun `the user's own on is the user's wish and ends a question and a refusal`() {
        ledger.setWish(UserWdWish.ASKING, "asked")
        WirelessDebuggingRefusalLatch.shared.onRefused("net|aa", 1)
        val s = service()
        wire = SETTINGS
        switchTo(true, s)
        assertEquals(UserWdWish.WANTS_ON, ledger.wish)
        assertEquals(WdActor.USER, ledger.onOwner)
        assertFalse(WirelessDebuggingRefusalLatch.shared.isLatched)
    }

    @Test
    fun `an on reported again after a process death, with an unseen off and on between, is not ours`() {
        ledger.recordChange(1, WdActor.OURS, "we switched it on before the process died")
        val s = service() // a new process: nothing seen yet
        wire = LAUNCHER
        switchTo(true, s)
        assertEquals("a repeat that is not our write never yields ours", WdActor.UNKNOWN, ledger.onOwner)
    }

    @Test
    fun `a quick toggle that reads on both times is not ours`() {
        ledger.recordChange(1, WdActor.OURS, "ours")
        val s = service()
        DaemonKeepAliveService::class.java.getDeclaredField("lastSeenWirelessDebuggingOn").apply { isAccessible = true }.set(s, true)
        wire = LAUNCHER
        switchTo(true, s)
        assertEquals(WdActor.UNKNOWN, ledger.onOwner)
    }

    @Test
    fun `an unreadable change drops the ledger's value and its ownership`() {
        ledger.recordChange(1, WdActor.OURS, "ours")
        val s = service()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R) // the fault redacts the app's read, so it is unknown
        handle(s)
        assertEquals(WdActor.UNKNOWN, ledger.onOwner)
        assertNull(ledger.lastKnownValueThisBoot())
    }

    @Test
    fun `ASK_USER with an Android settle posts nothing and leaves the wish alone`() {
        val s = service()
        val tracker = DaemonKeepAliveService::class.java.getDeclaredField("linkChanges").apply { isAccessible = true }.get(s) as com.baba.callvault.integrations.adb.WifiLinkChangeTracker
        tracker.note(android.os.SystemClock.elapsedRealtime(), "network lost") // a real change right at the off, screen on: the old rule asks
        wire = LAUNCHER
        handle(s)
        // Wi-Fi is gone by the settle: Android's doing, so nobody is asked.
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val cell = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(cell).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, cell)
        settle(s)
        assertFalse("no question for an Android-settled off", ledger.askedForCurrent)
        assertEquals(UserWdWish.NONE, ledger.wish)
    }

    @Test
    fun `an off nothing could look at is held, and the recorder that comes up later settles it without a tap`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false) // a truthful read needs no recorder
        val s = service()
        handle(s)
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        // The recorder comes up; the look back finds the network changed at that time.
        wire = ROAM
        RecorderConnection.onBinderReceived(recorder)
        assertTrue(WdRetroLook.run(app))
        assertEquals("not the user's act: back to what it was", UserWdWish.NONE, ledger.wish)
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
    }

    @Test
    fun `the look back is dropped when the switch changed again meanwhile, and records nothing over the newer value`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        val s = service()
        handle(s)
        settle(s)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        ledger.recordChange(1, WdActor.USER, "the user switched it on")
        wire = ROAM
        RecorderConnection.onBinderReceived(recorder)
        assertFalse(WdRetroLook.run(app))
        assertEquals(1, ledger.lastChange?.value)
        assertEquals(WdActor.USER, ledger.lastChange?.by)
    }

    @Test
    fun `a second unknown off a minute later is held as asking again but is the same question inside the rate limit`() {
        val s = service()
        wire = LAUNCHER
        handle(s); settle(s)
        assertTrue(ledger.askedForCurrent)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
        switchTo(true, s)  // the user's answer-less on... but nobody proves it: ends the asking
        assertEquals(UserWdWish.NONE, ledger.wish)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
        switchTo(false, s); settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertTrue("held as asked: the earlier notification stands", ledger.askedForCurrent)
    }

    @Test
    fun `an older recorder without the call, or one that answers nothing or another version, leaves the change unknown, not no`() {
        val answers = listOf<() -> String?>(
            { throw IllegalStateException("old daemon") }, { "" }, { null }, { "v1;adbmgr=none;focus=pkg:com.android.settings" },
        )
        for (answer in answers) {
            ledger.setWish(UserWdWish.NONE, "reset")
            every { recorder.wdEvidence(any()) } answers { answer() }
            val s = service()
            handle(s); settle(s)
            assertEquals(UserWdWish.ASKING, ledger.wish)
        }
    }

    @Test
    fun `the reason a probe had no answer is said, older recorder or no answer`() {
        every { recorder.wdEvidence(any()) } returns null
        RecorderWdEvidence.read(app, System.currentTimeMillis(), false)
        assertEquals("older recorder or no answer", RecorderWdEvidence.lastUnavailableReason)
        every { recorder.wdEvidence(any()) } returns ""
        RecorderWdEvidence.read(app, System.currentTimeMillis(), false)
        assertEquals("older recorder or no answer", RecorderWdEvidence.lastUnavailableReason)
    }

    @Test
    fun `a repeat on while the switch is held off for the user is the user's when they are seen at Settings`() {
        ledger.recordChange(1, WdActor.UNKNOWN, "seen on")
        ledger.setWish(UserWdWish.WANTS_OFF, "the user switched it off")
        val s = service()
        DaemonKeepAliveService::class.java.getDeclaredField("lastSeenWirelessDebuggingOn").apply { isAccessible = true }.set(s, true)
        wire = SETTINGS // the user's off was never delivered; this on is theirs
        switchTo(true, s)
        assertEquals(UserWdWish.WANTS_ON, ledger.wish)
        assertEquals(WdActor.USER, ledger.onOwner)
    }

    @Test
    fun `a repeat on with nobody at Settings changes nothing while the switch is held off`() {
        ledger.recordChange(1, WdActor.UNKNOWN, "seen on")
        ledger.setWish(UserWdWish.WANTS_OFF, "the user switched it off")
        val s = service()
        DaemonKeepAliveService::class.java.getDeclaredField("lastSeenWirelessDebuggingOn").apply { isAccessible = true }.set(s, true)
        wire = LAUNCHER
        switchTo(true, s)
        assertEquals(UserWdWish.WANTS_OFF, ledger.wish)
    }

    private val toolNoFocus = "v2;adbmgr=none;conn=none;cmd=none;proc=foreign;shizuku=none;focus=na"

    @Test
    fun `a foreign tool and a focus read that did not answer is asked about, not a third party's`() {
        val s = service()
        wire = toolNoFocus
        handle(s)
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertEquals(WdActor.UNKNOWN, ledger.lastChange?.by)
        assertTrue(ledger.askedForCurrent)
    }

    @Test
    fun `a foreign tool and a sleeping screen is a third party's, the user was not at Settings`() {
        val s = service()
        wire = "v2;adbmgr=none;conn=none;cmd=none;proc=foreign;shizuku=none;focus=asleep"
        handle(s)
        assertEquals(WdActor.THIRD_PARTY, ledger.lastChange?.by)
        assertEquals(UserWdWish.NONE, ledger.wish)
    }

    @Test
    fun `the look back never settles on a third-party fact, with no focus to show the user was away`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        val s = service()
        handle(s); settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        wire = toolNoFocus
        RecorderConnection.onBinderReceived(recorder)
        assertFalse(WdRetroLook.run(app))
        assertEquals("the question stands", UserWdWish.ASKING, ledger.wish)
    }

    @Test
    fun `the look back leaves an answer the user gave while it was looking`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        val s = service()
        handle(s); settle(s)
        wire = ROAM
        onProbe = { ledger.setWish(UserWdWish.WANTS_OFF, "the user answered while the probe ran") }
        RecorderConnection.onBinderReceived(recorder)
        assertFalse(WdRetroLook.run(app))
        assertEquals(UserWdWish.WANTS_OFF, ledger.wish)
    }

    /** Wi-Fi was reported lost just now (the service's own record), as it is when Wi-Fi goes a moment around the off. */
    private fun wifiLostJustNow(s: DaemonKeepAliveService) {
        DaemonKeepAliveService::class.java.getDeclaredField("lastWifiLostAtMs").apply { isAccessible = true }.set(s, android.os.SystemClock.elapsedRealtime())
    }

    private fun wifiGone() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val cell = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(cell).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, cell)
    }

    @Test
    fun `the user turns Wireless debugging off and then Wi-Fi off, it is asked about and never switched back on`() {
        val s = service()
        wifiLostJustNow(s) // Wi-Fi went right around the off: the cheap verdict is a network change, and the probe sees the user at Settings
        wire = SETTINGS
        handle(s)
        wifiGone()
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertTrue(ledger.askedForCurrent)
        assertFalse("the off is not proof that it was not the user's", WirelessDebuggingReading.userStateProven(app))
        assertEquals("nothing was written", 0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `a Wi-Fi drop with the system log's own line is Android's even with the user at Settings`() {
        val s = service()
        wifiLostJustNow(s)
        wire = ROAM_AND_SETTINGS // the line "Network disconnected. Disabling adbwifi": WD was on when Android disabled it
        handle(s)
        wifiGone()
        settle(s)
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertFalse(ledger.askedForCurrent)
    }

    @Test
    fun `an off that cannot be read again at the settle step is asked about, not left as nothing to say`() {
        val s = service()
        wire = LAUNCHER
        handle(s)
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } returns null // the switch can no longer be read
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
    }

    @Test
    fun `the user seen at an off Wi-Fi then dropped after is asked about too, the verdict at the off was the user's`() {
        val s = service()
        wire = SETTINGS
        handle(s) // cheap verdict unknown, the probe sees the user: USER pending
        wifiLostJustNow(s)
        wifiGone()
        settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertTrue(ledger.askedForCurrent)
    }

    @Test
    fun `a Shizuku boot start with a slow focus read keeps the question, and its later off never leads to a switch write`() {
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        WirelessDebuggingReading.recordOff(app, nonUser = true) // proof, so only the user's wish can hold a write back
        val s = service()
        wire = LAUNCHER
        handle(s); settle(s)                       // an unexplained off: ASKING
        assertEquals(UserWdWish.ASKING, ledger.wish)
        wire = "v2;adbmgr=none;conn=none;cmd=none;proc=foreign;shizuku=changed;focus=na" // the tool's on, the focus read did not answer
        switchTo(true, s)
        assertEquals("the question is not ended by a tool's on", UserWdWish.ASKING, ledger.wish)
        assertEquals(WdActor.UNKNOWN, ledger.onOwner)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
        wire = "v2;adbmgr=none;conn=none;cmd=none;proc=foreign;shizuku=changed;focus=asleep" // its later off, the screen asleep
        switchTo(false, s)
        assertEquals("still asked, nothing the tool did moved the wish", UserWdWish.ASKING, ledger.wish)
        assertTrue(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
        assertFalse("CallVault does not switch it on", AdbShell.enableWirelessDebugging(app))
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `an on with no recorder to look still ends the question, as decided`() {
        ledger.setWish(UserWdWish.ASKING, "an unknown off")
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val s = service()
        handle(s)
        assertEquals(UserWdWish.NONE, ledger.wish)
    }

    @Test
    fun `the reaction to our own adbd restart command is ours when the restart is on record, with nothing to look at`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        OwnAdbTraffic.noteCommand("tcpip:5555")
        val s = service()
        handle(s)
        assertFalse(AdbShell.userOffPending.isPending())
        assertEquals(WdActor.OURS, ledger.lastChange?.by)
        assertEquals(UserWdWish.NONE, ledger.wish)
    }

    @Test
    fun `an off with no restart command of ours on record is asked about, whatever else reacted`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        val s = service()
        handle(s); settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
    }

    @Test
    fun `an off just after our restart but with the user seen at Settings is asked about`() {
        OwnAdbTraffic.noteCommand("usb:")
        val s = service()
        wire = SETTINGS
        handle(s); settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
    }

    private fun lastOnAt(s: DaemonKeepAliveService, atElapsed: Long) {
        DaemonKeepAliveService::class.java.getDeclaredField("lastWirelessDebuggingOnAtMs").apply { isAccessible = true }.set(s, atElapsed)
        DaemonKeepAliveService::class.java.getDeclaredField("lastSeenWirelessDebuggingOn").apply { isAccessible = true }.set(s, true)
    }

    @Test
    fun `an off within the window after OUR on, with nothing to look at, is Android's revert`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        ledger.recordChange(1, WdActor.OURS, "our own on")
        val s = service()
        lastOnAt(s, android.os.SystemClock.elapsedRealtime() - 1_000)
        handle(s)
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
        assertEquals(UserWdWish.NONE, ledger.wish)
    }

    @Test
    fun `an off within the window after an on that was not ours is asked about`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        ledger.recordChange(1, WdActor.USER, "the user's on")
        val s = service()
        lastOnAt(s, android.os.SystemClock.elapsedRealtime() - 1_000)
        handle(s); settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
    }

    @Test
    fun `an awake locked screen is unknown to the probe and a sleeping one is known, a foreign tool at a locked screen is asked about`() {
        val s = service()
        val km = shadowOf(app.getSystemService(android.app.KeyguardManager::class.java))
        km.setKeyguardLocked(true)
        val m = DaemonKeepAliveService::class.java.getDeclaredMethod("screenAsleepKnown").apply { isAccessible = true }
        assertNull("awake and locked: a lock-screen tile may toggle it", m.invoke(s))
        km.setKeyguardLocked(false)
        assertEquals(false, m.invoke(s))
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).turnScreenOn(false)
        assertEquals(true, m.invoke(s))
        wire = "v2;adbmgr=none;conn=none;cmd=none;proc=foreign;shizuku=none;focus=locked"
        km.setKeyguardLocked(true)
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).turnScreenOn(true)
        handle(s); settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
    }

    private fun ourOnSeenAt(s: DaemonKeepAliveService, msAgo: Long?) {
        ledger.recordChange(1, WdActor.OURS, "our own on")
        AdbShell.markOwnWirelessDebuggingWrite(1)
        if (msAgo != null) lastOnAt(s, android.os.SystemClock.elapsedRealtime() - msAgo)
    }

    @Test
    fun `our on was seen and the user switched it off 5 s later with no recorder, it is asked about and never re-enabled`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        val s = service()
        ourOnSeenAt(s, msAgo = 5_000)
        handle(s); settle(s)
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertTrue(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
        assertEquals(WdActor.UNKNOWN, ledger.lastChange?.by)
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        assertFalse("CallVault does not switch it on", AdbShell.enableWirelessDebugging(app))
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `an off inside the revert window after our on that was seen is still Android's refusal`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        val s = service()
        ourOnSeenAt(s, msAgo = 1_000)
        handle(s)
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
    }

    @Test
    fun `an off after our on that the observer never saw is Android's refusal`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        val s = service() // the observer has seen nothing yet
        ledger.recordChange(1, WdActor.OURS, "our own on")
        AdbShell.markOwnWirelessDebuggingWrite(1)
        handle(s)
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertEquals(WdActor.ANDROID, ledger.lastChange?.by)
    }
}
