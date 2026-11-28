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
import android.os.PowerManager
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.RecorderConnection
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

/**
 * N2-113 and design W1-G04 §2.3: every caller of [AdbSettingsWriter] in the restore, revival and enable paths stands down while Samsung Auto
 * Blocker blocks. Real paths, the real writer and real Settings; only the Auto Blocker key READ is faked (the debug fault). Each row is also
 * run with Auto Blocker off, so the stand-down is what stops the write, not a missing precondition.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwitchWriterStandDownTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver

    @Volatile private var pumping = true
    private val clockPump = Thread {
        while (pumping) {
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
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        Settings.Global.putInt(cr, "adb_enabled", 0)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(false)
        RecorderConnection.forceClear("test setup")
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
        // Screen off: the restorer's own policy would RESTORE (no one at the phone to ask).
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(false)
        ShadowSystemProperties.override("init.svc.adbd", "stopped")
        ShadowSystemProperties.override("service.adb.tcp.port", "")
    }

    @After
    fun tearDown() {
        AdbShell.forgetTraceGatesForTest() // leave the fork clean for the next class
        pumping = false
        clockPump.interrupt()
        AutoBlockerFault.set(context, null)
        RecorderConnection.forceClear("test teardown")
        ShadowSystemProperties.override("init.svc.adbd", "")
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        AdbShell.forgetRevivalStateForTest()
    }

    private fun events() = UsbDebuggingEvents.readForReport(context).orEmpty()
    private fun usb() = Settings.Global.getInt(cr, "adb_enabled", -1)
    private fun wd() = Settings.Global.getInt(cr, "adb_wifi_enabled", -1)

    @Test
    fun `the USB restorer writes nothing while Auto Blocker blocks, and says so (N2-113)`() {
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertFalse(UsbDebuggingRestorer.onUsbDebuggingOff(context, needsAdb = true))
        assertEquals("no adb_enabled write", 0, usb())
        assertFalse(events(), events().contains("setting write adb_enabled=1"))
        assertTrue(events(), events().contains("USB debugging restore: NONE, Samsung Auto Blocker is blocking ("))
    }

    @Test
    fun `without Auto Blocker the same USB-off is restored, so the stand-down is what stopped it`() {
        AutoBlockerFault.set(context, AutoBlockerFault.OFF)
        UsbDebuggingRestorer.onUsbDebuggingOff(context, needsAdb = true)
        assertEquals(1, usb())
    }

    @Test
    fun `the revival and the switch-on write nothing while Auto Blocker blocks, and write without it`() {
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertEquals(AdbdRevival.NOTHING, AdbShell.reviveAdbdIfStopped(context, "stand-down test"))
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertEquals(0, wd())
        AutoBlockerFault.set(context, AutoBlockerFault.OFF)
        assertTrue(AdbShell.enableWirelessDebugging(context))
        assertEquals(1, wd())
    }

    @Test
    fun `Auto Blocker striking during the restorer's settle stops the write (M1)`() {
        AutoBlockerFault.set(context, AutoBlockerFault.OFF)
        val original = UsbDebuggingRestorer.settle
        UsbDebuggingRestorer.settle = { AutoBlockerFault.set(context, AutoBlockerFault.ON) } // the block lands inside the 1.5 s settle
        try {
            assertFalse(UsbDebuggingRestorer.onUsbDebuggingOff(context, needsAdb = true))
        } finally {
            UsbDebuggingRestorer.settle = original
        }
        assertEquals("no adb_enabled write", 0, usb())
        assertTrue(events(), events().contains("USB debugging restore: stopped before the write, Samsung Auto Blocker is blocking now ("))
    }

    // --- M2: every caller of AdbSettingsWriter, enumerated from the sources ---

    /** Callers that may write without asking Auto Blocker, each with its reason. A new caller fails until it checks or is listed here. */
    private val exempt = mapOf(
        "SettingsReliabilityRows.kt" to "the user's own tap on the USB debugging row in Settings",
        "KeepPaired.kt" to "adb_allowed_connection_time is not a debugging switch; Auto Blocker does not answer it",
        // Round 3 (L2): the recorder-side shell writer, scanned too. It runs in the recorder process (Shizuku tcp mode), which cannot read the
        // app's Auto Blocker verdict, and it only ever writes Wireless debugging OFF, putting back the off that Android's own approval turned on.
        // Writing a switch off never fights Auto Blocker, which turns the switches off itself.
        "KeptSwitchApproval.kt" to "recorder process, Shizuku tcp mode: only puts back an off after Android's own approval on; an off never fights Auto Blocker",
    )

    /** App-side writer calls, and the recorder-side shell writer's calls (not its declaration). */
    private val call = Regex("""AdbSettingsWriter\.(write|writeUsbDebugging)\(|(?<!fun )\bwriteWirelessDebuggingOff\(\)""")

    /** The body of the function around [at]: the nearest fun declaration before it whose body braces enclose it (default-value lambdas skipped). */
    private fun enclosing(src: String, at: Int): String {
        var start = src.lastIndexOf("fun ", at)
        while (start >= 0) {
            // The body starts at the first brace after the parameter list's closing parenthesis.
            val paren = src.indexOf('(', start)
            var p = 0
            var close = paren
            for (i in paren until src.length) {
                when (src[i]) { '(' -> p++; ')' -> { p--; if (p == 0) { close = i; break } } }
            }
            val open = src.indexOf('{', close)
            var depth = 0
            var end = -1
            for (i in open until src.length) {
                when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) { end = i; break } } }
            }
            if (end >= at) return src.substring(start, end + 1)
            start = src.lastIndexOf("fun ", start - 1)
        }
        return ""
    }

    private fun ungated(name: String, src: String): List<String> = call.findAll(src).mapNotNull { m ->
        val body = enclosing(src, m.range.first)
        val line = src.substring(0, m.range.first).count { it == '\n' } + 1
        if (body.contains("AutoBlocker.isBlocking(") || name in exempt) null else "$name:$line"
    }.toList()

    @Test
    fun `every caller of AdbSettingsWriter checks Auto Blocker in the same function, or is listed with a reason`() {
        val root = listOf("src/main/java", "app/src/main/java").map { java.io.File(it) }.first { it.isDirectory }
        val sites = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "AdbSettingsWriter.kt" }
            .flatMap { f -> ungated(f.name, f.readText()).asSequence() }.toList()
        assertEquals("callers of AdbSettingsWriter that write without asking AutoBlocker.isBlocking", emptyList<String>(), sites)
        val callers = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "AdbSettingsWriter.kt" && call.containsMatchIn(it.readText()) }.count()
        assertTrue("the scan finds the callers ($callers)", callers >= 5)
        val recorderSide = root.walkTopDown().filter { it.isFile && it.name == "KeptSwitchApproval.kt" }.single().readText()
        assertTrue("the recorder-side writer is part of the inventory", call.containsMatchIn(recorderSide))
    }

    @Test
    fun `the inventory trips on a sample caller with no check`() {
        val sample = "object X {\n    fun restore(c: Context) {\n        AdbSettingsWriter.write(c, AdbSettingsWriter.WD, \"1\")\n    }\n}\n"
        assertEquals(listOf("X.kt:3"), ungated("X.kt", sample))
        val gated = sample.replace("AdbSettingsWriter.write", "if (AutoBlocker.isBlocking(c)) return\n        AdbSettingsWriter.write")
        assertEquals(emptyList<String>(), ungated("X.kt", gated))
    }
}
