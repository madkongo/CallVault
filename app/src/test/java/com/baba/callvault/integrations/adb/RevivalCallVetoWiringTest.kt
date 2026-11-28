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
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.LocalFallbackLease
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
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowSystemProperties
import java.io.File

/**
 * N2-010 through the real revival (AdbShell.reviveAdbdIfStopped) and the real writer: a ringing call with adbd stopped, Wireless debugging
 * reading on and no recorder at all is cycled, because nothing can be dropped; the same ring with something to protect is not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RevivalCallVetoWiringTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver

    /** Robolectric's clock stands still, and the revival waits for adbd against it: this moves it on, as time would. */
    @Volatile private var pumping = true
    @Volatile private var adbdUpAfterOff = false
    private val clockPump = Thread {
        while (pumping) {
            if (adbdUpAfterOff && Settings.Global.getInt(cr, "adb_wifi_enabled", -1) == 0) ShadowSystemProperties.override("init.svc.adbd", "running")
            ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(500))
            try { Thread.sleep(25) } catch (_: InterruptedException) { return@Thread }
        }
    }.apply { isDaemon = true; name = "test-clock-pump" }

    @Before
    fun setUp() {
        AdbShell.forgetTraceGatesForTest() // the gates are process-wide and Robolectric never refills their windows (round 4)
        pumping = true
        clockPump.start()
        context.getSharedPreferences(AutoBlockerStore.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("cv_adb_write_block", Context.MODE_PRIVATE).edit().clear().commit()
        AutoBlocker.forgetLogStateForTest()
        BoundedCall.forgetForTest()
        AdbShell.forgetFirstOwnOnWriteForTest()
        AdbShell.forgetRevivalStateForTest()
        WdLedger.current().resetForNewBoot()
        AdbSettingsWriter.forgetLogThinningForTest()
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        Settings.Global.putInt(cr, "adb_enabled", 0)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(false)
        RecorderConnection.forceClear("test setup")
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_RINGING)
        ShadowSystemProperties.override("init.svc.adbd", "stopped")
        ShadowSystemProperties.override("service.adb.tcp.port", "")
    }

    @After
    fun tearDown() {
        AdbShell.forgetTraceGatesForTest() // leave the fork clean for the next class
        pumping = false
        clockPump.interrupt()
        while (LocalFallbackLease.shared.active) LocalFallbackLease.shared.exit()
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
        RecorderConnection.forceClear("test teardown")
        ShadowSystemProperties.override("init.svc.adbd", "")
        AdbShell.forgetRevivalStateForTest()
    }

    private fun events() = UsbDebuggingEvents.readForReport(context).orEmpty()

    @Test
    fun `a ringing call with no recorder anywhere is cycled, through the writer, and the always-on log says why`() {
        assertEquals(AdbdRevival.CYCLE_WIRELESS_DEBUGGING, AdbShell.reviveAdbdIfStopped(context, "test ring"))
        val log = events()
        assertTrue(log, log.contains("cycled during a call: no recorder existed to drop"))
        assertTrue("the off half was written, not refused for the call: $log", log.contains("setting write adb_wifi_enabled=0 plan=APP_ONLY: WRITTEN"))
        assertEquals("the cycle ends where it started", 1, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `the same ring with a local-fallback recording is vetoed and writes nothing`() {
        LocalFallbackLease.shared.enter()
        assertEquals(AdbdRevival.NOTHING, AdbShell.reviveAdbdIfStopped(context, "test ring"))
        val log = events()
        assertFalse(log, log.contains("setting write adb_wifi_enabled=0"))
        assertEquals(1, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `the cycle guard counts an unreadable call state as a call`() {
        val src = File(listOf(
            "src/main/java/com/baba/callvault/integrations/adb/AdbShell.kt",
            "app/src/main/java/com/baba/callvault/integrations/adb/AdbShell.kt",
        ).first { File(it).exists() }).readText()
        val body = braceBlock(src, "fun vetoCycle(): Boolean")
        assertTrue(body, body.contains("CallInProgressGate.isCallInProgress(context)"))
        assertTrue(body, body.contains(".getOrNull()"))
        assertFalse("an unreadable call state must never read as no call", body.contains("getOrDefault(false)"))
        assertTrue(body.contains("nothingToProtectNow(context)"))
    }

    /** The block that follows [header], by brace matching (never a fixed character window). */
    private fun braceBlock(src: String, header: String): String {
        val start = src.indexOf(header)
        assertTrue("$header not found", start >= 0)
        val open = src.indexOf('{', start)
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) return src.substring(start, i + 1) } }
        }
        error("unbalanced braces after $header")
    }

    @Test
    fun `adbd coming back between the off and the on during a call still gets the on written (M4)`() {
        // The pump plays init: the moment our 0 lands, adbd reads running again, so a re-asked "nothing to protect" would say no.
        adbdUpAfterOff = true
        assertEquals(AdbdRevival.CYCLE_WIRELESS_DEBUGGING, AdbShell.reviveAdbdIfStopped(context, "test ring"))
        val log = events()
        assertTrue(log, log.contains("setting write during a call: allowed, ON_HALF_PUTS_BACK_OUR_OWN_OFF"))
        assertEquals("our own off is never left standing", 1, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }
}
