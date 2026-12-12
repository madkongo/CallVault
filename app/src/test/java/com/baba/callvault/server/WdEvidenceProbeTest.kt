package com.baba.callvault.server

import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G04-A (BabApps #434): the recorder's probes. The lines here are the REAL ones captured on the OnePlus 9 Pro (OxygenOS, 2026-11-26, step D1; the raw
 * files are in the review archive), not guesses; timestamps are the captured ones. A string marked "unmeasured" is AOSP's wording, not seen on the phone.
 */
class WdEvidenceProbeTest {
    private val own = "com.baba.callvault"

    private fun clockAt(h: Int, m: Int, s: Int): Long = Calendar.getInstance().apply { set(2026, 10, 26, h, m, s); set(Calendar.MILLISECOND, 0) }.timeInMillis

    private fun hhmmss(h: Int, m: Int, s: Int) = "%02d:%02d:%02d".format(h, m, s)

    private fun lines(at: Long, vararg raw: String) = WdEvidenceProbe.inWindow(raw.toList(), at, at)

    // ---- the system log ----

    private val wifiDrop = "11-26 16:18:57.424  2194  2194 I AdbDebuggingManager: Network disconnected. Disabling adbwifi."
    private val readFailed = "11-26 16:18:57.460  2194  5391 W AdbDebuggingManager: Read failed with count -1"
    private val wdOffBySettings = "11-26 16:18:13.502 12390 12394 I adbd    : adb wifi stopped"
    private val wdOnLines = listOf(
        "11-26 16:17:45.108 12390 12394 I adbd    : persist.adb.tls_server.enable changed to 1",
        "11-26 16:17:45.108 12390 12394 I adbd    : adbwifi started on port 39601",
        "11-26 16:17:45.111 12390 12394 I adbd    : TlsServer running on port 39601",
    )
    private val disconnectKey = "11-26 16:20:00.100  2194  5391 D AdbDebuggingManager: Received WIFI TLS disconnect key message: QUFB"

    @Test
    fun `the Wi-Fi drop line is a network change, and only that line`() {
        assertTrue(WdEvidenceProbe.networkChangeLogged(listOf(wifiDrop)))
        assertTrue("AOSP's wording, unmeasured", WdEvidenceProbe.networkChangeLogged(listOf("11-26 16:18:57.424  2194  2194 I AdbDebuggingManager: Detected wifi network change")))
    }

    @Test
    fun `switching Wireless debugging off or on by settings is no network change`() {
        assertFalse(WdEvidenceProbe.networkChangeLogged(listOf(wdOffBySettings, readFailed)))
        assertFalse(WdEvidenceProbe.networkChangeLogged(wdOnLines))
    }

    @Test
    fun `a key message is never a network change, whatever it says`() {
        assertFalse(WdEvidenceProbe.networkChangeLogged(listOf(disconnectKey)))
        assertFalse(WdEvidenceProbe.networkChangeLogged(listOf("D AdbDebuggingManager: Received WIFI TLS disconnect key message: Network disconnected. Disabling adbwifi.")))
    }

    @Test
    fun `an unrelated line that mentions a network is no network change`() {
        assertFalse(WdEvidenceProbe.networkChangeLogged(listOf("11-26 16:18:57.424  2194  2194 I SomeOther: Network disconnected. Disabling adbwifi.")))
    }

    private fun at() = clockAt(16, 20, 0)

    @Test
    fun `the three measured connect forms are connects, the system's one carries a key`() {
        val l = lines(
            at(),
            "11-26 16:20:00.100  2194  5391 D AdbDebuggingManager: Received WIFI TLS connected key message: QUFBQg== user@host",
            "11-26 16:20:00.200 12390 12400 I adbd    : adbd_wifi_secure_connect: connected host-7",
            "11-26 16:20:00.300 12390 12400 I adbd    : New TLS connection [fd=33]",
        )
        val c = WdEvidenceProbe.tlsConnects(l)
        assertEquals(3, c.size)
        assertEquals(listOf(false, true, true), c.map { it.first == "-" })
    }

    @Test
    fun `nothing else the log says about TLS is a connect`() {
        val l = lines(
            at(), disconnectKey,
            "11-26 16:20:00.100 12390 12400 I adbd    : ADB wifi device disconnected",
            "11-26 16:20:00.100 12390 12400 I adbd    : [server]: Initializing adbwifi TlsConnection",
            "11-26 16:20:00.100  2194  5391 I AdbDebuggingManager: Starting TLS service after adbd socket connected",
            "11-26 16:20:00.100  2194  5391 I AdbDebuggingManager: Stopping TLS service after adbd socket disconnected",
            "11-26 16:20:00.100  2194  5391 I AdbDebuggingManager: Registering service 'adb-1497ef5b-bvibOq._adb-tls-connect._tcp:42349' with Framework",
            "11-26 16:20:00.100  2194  5391 I AdbDebuggingManager: Unregister service 'adb-1497ef5b-bvibOq._adb-tls-connect._tcp' with Framework",
            "11-26 16:20:00.100  2194  5391 D AdbDebuggingManager: Received connected key message: QUFB",
        )
        assertEquals(emptyList<Pair<String, Long>>(), WdEvidenceProbe.tlsConnects(l))
    }

    @Test
    fun `a command that touches the Wi-Fi switch is counted, the Mac's read and write alike, and our own launch is not`() {
        val l = lines(
            at(),
            "11-26 16:20:00.100 12390 12390 I adbd    : adbd service requested 'shell,v2,TERM=xterm-256color,raw:settings put global adb_wifi_enabled 0'",
            "11-26 16:20:00.200 12390 12390 I adbd    : adbd service requested 'shell,v2,TERM=xterm-256color,raw:svc wifi disable'",
            "11-26 16:20:00.300 12390 12390 I adbd    : adbd service requested 'shell,v2,TERM=xterm-256color,raw:cmd wifi status'",
            "11-26 16:20:00.400 12390 12390 I adbd    : adbd service requested 'shell:setsid sh -c 'CLASSPATH=/data/app/x/base.apk exec app_process /system/bin com.baba.callvault.server.RecorderServer''",
            "11-26 16:20:00.500 12390 12390 I adbd    : adbd service requested 'sync:'",
            "11-26 16:20:00.600 12390 12390 I adbd    : adbd service requested 'tcpip:5555'",
        )
        val c = WdEvidenceProbe.wifiCommands(l)
        assertEquals(3, c.size)
        assertEquals("the same command the app would record for itself gives the same hash",
            com.baba.callvault.integrations.adb.OwnAdbTraffic.hashOf("settings put global adb_wifi_enabled 0"), c[0].first)
    }

    @Test
    fun `the log time is read from the line, in the year nearest the change, and the window is 15 s`() {
        val at = clockAt(16, 18, 57)
        val inside = "11-26 16:18:50.000  1  1 I adbd    : x"
        val outside = "11-26 16:18:30.000  1  1 I adbd    : x"
        assertEquals(1, WdEvidenceProbe.inWindow(listOf(inside, outside, "no stamp here"), at, at).size)
    }

    @Test
    fun `the log start on the command line is digits and a dot`() {
        assertEquals("1700000000.005", WdEvidenceProbe.epochArg(1_700_000_000_005L))
        assertEquals("0.000", WdEvidenceProbe.epochArg(-5L))
    }

    @Test
    fun `events are said as hash at second, or none`() {
        assertEquals("none", WdEvidenceProbe.encodeEvents(emptyList()))
        assertEquals("ab@5,cd@6", WdEvidenceProbe.encodeEvents(listOf("ab" to 5L, "cd" to 6L)))
    }

    // ---- processes: the measured shapes ----

    private fun ps(vararg rows: String) = (listOf("USER           PID STIME ARGS                       ") + rows).joinToString("\n")

    @Test
    fun `a sleep started next to the change is a foreign process, with the measured row shape`() {
        val at = clockAt(16, 19, 55)
        val list = ps(
            "root             1 13:04:21 init second_stage",
            "shell        12390 13:05:13 adbd --root_seclabel=u:r:su:s0 --tim_seclabel=u:r:adbd_tradeinmode:s0",
            "shell        12451 13:05:14 shizuku_server",
            "shell        25601 16:19:53 sleep 300",
        )
        assertEquals(true, WdEvidenceProbe.foreignShellProcessStarted(list, at, own))
    }

    @Test
    fun `adbd, the Shizuku server and our helpers never count as a foreign tool, even when they start at that second`() {
        val at = clockAt(16, 19, 55)
        val list = ps(
            "shell        12390 ${hhmmss(16, 19, 55)} adbd --root_seclabel=u:r:su:s0",
            "shell        12451 ${hhmmss(16, 19, 55)} shizuku_server",
            "shell        12452 ${hhmmss(16, 19, 55)} getprop init.svc.adbd",
            "shell        12453 ${hhmmss(16, 19, 55)} setprop log.tag.x V",
            "shell        12454 ${hhmmss(16, 19, 55)} pgrep -f RecorderServer",
            "shell        12455 ${hhmmss(16, 19, 55)} /system/bin/pidof adbd",
            "shell        12456 ${hhmmss(16, 19, 55)} pkill -f x",
            "shell        12457 ${hhmmss(16, 19, 55)} settings get global adb_wifi_enabled",
            "shell        12458 ${hhmmss(16, 19, 55)} sh",
            "shell        12459 ${hhmmss(16, 19, 55)} app_process /system/bin com.baba.callvault.server.RecorderServer",
        )
        assertEquals(false, WdEvidenceProbe.foreignShellProcessStarted(list, at, own))
    }

    @Test
    fun `a process that started long before the change is not foreign`() {
        assertEquals(false, WdEvidenceProbe.foreignShellProcessStarted(ps("shell 25601 12:00:00 sleep 300"), clockAt(16, 19, 55), own))
    }

    @Test
    fun `a date form of the start time is unmeasured and gives no answer`() {
        assertNull(WdEvidenceProbe.foreignShellProcessStarted(ps("shell 9 Nov26 /x/y"), clockAt(10, 0, 0), own))
        assertNull(WdEvidenceProbe.foreignShellProcessStarted("USER PID STIME ARGS", 0L, own))
    }

    @Test
    fun `the Shizuku server that began near the change is found, an old one is not, midnight does not break the window`() {
        assertEquals(true, WdEvidenceProbe.shizukuServerStarted(ps("shell 12451 13:05:14 shizuku_server"), clockAt(13, 5, 14)))
        assertEquals(false, WdEvidenceProbe.shizukuServerStarted(ps("shell 12451 13:05:14 shizuku_server"), clockAt(16, 19, 55)))
        assertEquals(true, WdEvidenceProbe.shizukuServerStarted(ps("shell 5000 23:59:58 shizuku_server"), clockAt(0, 0, 5)))
    }

    // ---- the focused window: the measured shapes ----

    private val lockedAwake = """
        mCurrentFocus=Window{24ef93b u0 NotificationShade}
        mAwake=true mScreenOnEarly=true mScreenOnFully=true
        isKeyguardShowing=true
    """.trimIndent()
    private val asleep = """
        mCurrentFocus=Window{24ef93b u0 NotificationShade}
        mAwake=false mScreenOnEarly=false mScreenOnFully=false
        isKeyguardShowing=true
    """.trimIndent()

    @Test
    fun `a locked phone's focus is the NotificationShade and says locked, an asleep one says asleep`() {
        assertEquals("locked", WdEvidenceProbe.focusOf(lockedAwake))
        assertEquals("asleep", WdEvidenceProbe.focusOf(asleep))
    }

    @Test
    fun `awake and unlocked, the shade and an app window are told apart (unmeasured shapes, kept conservative)`() {
        val awake = "mAwake=true mScreenOnEarly=true\nisKeyguardShowing=false\n"
        assertEquals("shade", WdEvidenceProbe.focusOf(awake + "mCurrentFocus=Window{1a2b3c u0 NotificationShade}"))
        assertEquals("pkg:com.android.settings", WdEvidenceProbe.focusOf(awake + "mCurrentFocus=Window{1a2b3c u0 com.android.settings/com.android.settings.SubSettings}"))
        assertEquals("na", WdEvidenceProbe.focusOf(awake + "mCurrentFocus=null"))
        assertEquals("na", WdEvidenceProbe.focusOf(""))
    }

    @Test
    fun `the key word hashes the same way the app hashes its own`() {
        val h = WdEvidenceProbe.tlsConnects(lines(at(), "11-26 16:20:00.100  2194  5391 D AdbDebuggingManager: Received WIFI TLS connected key message: WORD user@host"))
        assertEquals(com.baba.callvault.integrations.adb.OwnAdbTraffic.hashOf("WORD"), h.single().first)
        assertNotNull(h)
    }
}
