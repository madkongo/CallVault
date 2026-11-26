package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * G04-A (BabApps #434): the recorder's probes read what the app cannot. The sample outputs here are 📐 assumed from AOSP and toybox, NOT measured
 * on a phone: step D1 measures the real strings on the OnePlus 9 Pro. They prove the parsers do what they say on those shapes, nothing more.
 */
class WdEvidenceProbeTest {
    private val own = "com.baba.callvault"

    @Test
    fun `the access point is hashed and the raw value is never in the hash`() {
        val status = "Wifi is connected to \"Home\"\n WifiInfo: SSID: \"Home\", BSSID: AA:BB:CC:DD:EE:FF, MAC: 02:00:00:00:00:00"
        val hash = WdEvidenceProbe.bssidHash(status)
        assertNotNull(hash)
        assertEquals(12, hash!!.length)
        assertFalse(hash.contains("aa", ignoreCase = true) && hash.contains(":"))
        assertEquals(hash, WdEvidenceProbe.bssidHash(status.replace("AA:BB", "aa:bb")))
    }

    @Test
    fun `a hidden or missing access point has no hash`() {
        assertNull(WdEvidenceProbe.bssidHash("WifiInfo: SSID: <unknown ssid>, BSSID: 02:00:00:00:00:00"))
        assertNull(WdEvidenceProbe.bssidHash("Wifi is disabled"))
    }

    @Test
    fun `the system's network-change line is found, an unrelated line is not`() {
        assertTrue(WdEvidenceProbe.networkChangeLogged("01-01 10:00:00.000  1000  1000 I AdbDebuggingManager: Network disconnected; disabling adb wifi"))
        assertTrue(WdEvidenceProbe.networkChangeLogged("I AdbDebuggingManager: Wi-Fi network changed, disabling wireless debugging"))
        assertFalse(WdEvidenceProbe.networkChangeLogged("I AdbDebuggingManager: Adb wifi is enabled"))
        assertFalse(WdEvidenceProbe.networkChangeLogged("I SomeOther: network changed"))
    }

    @Test
    fun `a TLS connect line is found in the adbd or manager tags only`() {
        assertTrue(WdEvidenceProbe.foreignTlsConnect("I adbd: TLS connection accepted from 192.168.1.5"))
        assertFalse(WdEvidenceProbe.foreignTlsConnect("I adbd: USB connect"))
        assertFalse(WdEvidenceProbe.foreignTlsConnect("I other: TLS connect"))
    }

    private fun clockAt(h: Int, m: Int, s: Int): Long = Calendar.getInstance().apply { set(2026, 10, 26, h, m, s); set(Calendar.MILLISECOND, 0) }.timeInMillis

    private fun hhmmss(h: Int, m: Int, s: Int) = "%02d:%02d:%02d".format(h, m, s)

    private fun ps(vararg rows: String) = (listOf("USER PID STIME ARGS") + rows).joinToString("\n")

    @Test
    fun `a shell process that is not ours and began near the change is foreign`() {
        val at = clockAt(10, 0, 30)
        val list = ps("shell 4001 ${hhmmss(10, 0, 25)} /system/bin/some_tool --serve", "shell 3000 08:00:00 sh")
        assertEquals(true, WdEvidenceProbe.foreignShellProcessStarted(list, at, own, 0L))
    }

    @Test
    fun `our own recorder, the shell tools and old processes are not foreign`() {
        val at = clockAt(10, 0, 30)
        val list = ps(
            "shell 4001 ${hhmmss(10, 0, 29)} app_process /system/bin com.baba.callvault.server.RecorderServer",
            "shell 4002 ${hhmmss(10, 0, 29)} /system/bin/ps -A -o USER,PID,STIME,ARGS",
            "shell 4003 ${hhmmss(10, 0, 29)} logcat -d",
            "shell 3000 08:00:00 /system/bin/old_tool",
        )
        assertEquals(false, WdEvidenceProbe.foreignShellProcessStarted(list, at, own, 0L))
    }

    @Test
    fun `a list with no shell rows or no parseable times cannot answer`() {
        assertNull(WdEvidenceProbe.foreignShellProcessStarted("USER PID STIME ARGS", 0L, own, 0L))
        assertNull(WdEvidenceProbe.foreignShellProcessStarted(ps("shell 9 Nov26 /x/y"), clockAt(10, 0, 0), own, 0L))
    }

    @Test
    fun `a Shizuku server that began near the change is found, an old one is not`() {
        val at = clockAt(10, 0, 30)
        assertEquals(true, WdEvidenceProbe.shizukuServerStarted(ps("shell 5000 ${hhmmss(10, 0, 20)} shizuku_server --debug"), at, 0L))
        assertEquals(false, WdEvidenceProbe.shizukuServerStarted(ps("shell 5000 07:00:00 shizuku_server --debug"), at, 0L))
    }

    @Test
    fun `midnight does not break the window`() {
        val at = clockAt(0, 0, 5)
        assertEquals(true, WdEvidenceProbe.shizukuServerStarted(ps("shell 5000 23:59:58 shizuku_server"), at, 0L))
    }

    @Test
    fun `the focused window is the shade, an app package, or nothing`() {
        assertEquals("shade", WdEvidenceProbe.focusOf("  mCurrentFocus=Window{1a2b3c u0 NotificationShade}"))
        assertEquals("pkg:com.android.settings", WdEvidenceProbe.focusOf("  mCurrentFocus=Window{1a2b3c u0 com.android.settings/com.android.settings.SubSettings}"))
        assertEquals("na", WdEvidenceProbe.focusOf("  mCurrentFocus=null"))
        assertEquals("na", WdEvidenceProbe.focusOf(""))
    }

    @Test
    fun `the log time on the command line is digits and a dot`() {
        assertEquals("1700000000.005", WdEvidenceProbe.epochArg(1_700_000_000_005L))
        assertEquals("0.000", WdEvidenceProbe.epochArg(-5L))
    }
}
