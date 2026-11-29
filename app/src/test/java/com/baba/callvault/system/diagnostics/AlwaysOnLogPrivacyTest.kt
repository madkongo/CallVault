package com.baba.callvault.system.diagnostics

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.SetupJournal
import com.baba.callvault.utils.storeRawForTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G-4 (BabApps #402): the behaviour half of the always-on privacy guard. One line that holds every private value goes
 * through the four always-on sinks, the stored text is read back, and none of the values may survive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlwaysOnLogPrivacyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val phone = "+972541234567"
    private val lanIp = "192.168.1.23"
    private val contact = "Dana Levi"
    private val fileName = "20261126_101234.123+0200_out_Dana Levi.m4a"
    private val uriFolder = "primary%3ACallVault%2FDana%20Levi"
    private val line = "saved $fileName from $phone via $lanIp:5555 at content://com.android.externalstorage.documents/tree/$uriFolder"

    private fun assertClean(sink: String, stored: String?) {
        val text = stored.orEmpty()
        assertTrue("$sink stored nothing", text.isNotBlank())
        listOf(phone, "541234567", lanIp, contact, "Dana", "Levi", uriFolder).forEach {
            assertFalse("$sink kept '$it': $text", text.contains(it))
        }
    }

    @Test
    fun theRedactorRemovesEveryPrivateValue() {
        val cleaned = AlwaysOnRedactor.clean(line)
        listOf(phone, lanIp, contact, uriFolder).forEach { assertFalse("kept '$it': $cleaned", cleaned.contains(it)) }
    }

    @Test
    fun appLoggerRedactForReportRemovesEveryPrivateValue() {
        val cleaned = AppLogger.redactForReport(line)
        listOf(phone, lanIp, contact, uriFolder).forEach { assertFalse("kept '$it': $cleaned", cleaned.contains(it)) }
    }

    @Test
    fun usbDebuggingEventsKeepsNoPrivateValue() {
        UsbDebuggingEvents.record(context, rawSkeletonLine(line))
        UsbDebuggingEvents.record(context, rawSystemLine(line))
        assertClean("UsbDebuggingEvents", UsbDebuggingEvents.readForReport(context))
    }

    @Test
    fun transportTimelineKeepsNoPrivateValue() {
        File(context.filesDir, "usb_debugging_events.txt").delete()
        TransportTimeline.event(context, rawSkeletonLine(line))
        TransportTimeline.event(context, rawSystemLine(line))
        assertClean("TransportTimeline", UsbDebuggingEvents.readForReport(context))
    }

    @Test
    fun callEndLogKeepsNoPrivateValue() {
        File(context.filesDir, "usb_debugging_events.txt").delete()
        CallEndLog.record(context, rawSkeletonLine(line))
        CallEndLog.record(context, rawSystemLine(line))
        assertClean("CallEndLog", UsbDebuggingEvents.readForReport(context))
    }

    @Test
    fun setupJournalKeepsNoPrivateValue() {
        File(context.filesDir, "setup-journal.log").delete()
        SetupJournal.init(context)
        SetupJournal.clear()
        SetupJournal.storeRawForTest("CV:SetupReport", "2026-11-26 10:12:34.123 [I] CV:SetupReport: $line")
        assertClean("SetupJournal", SetupJournal.readForReport())
    }

    // ---- what must NOT be hidden (M1): diagnostic numbers a report reader needs ----

    private fun cleaned(line: String) = AlwaysOnRedactor.clean(line)

    @Test
    fun buildAndVersionStringsAreNotAddresses() {
        val lines = listOf(
            "rom=CPH2581_16.0.9.400(EX01)",
            "rom=CPH2581_16.0.9.40(EX01)",
            "BVL-N49 8.0.0.168(EX01) boot",
            "installed 2.5.2.0-a17 over 2.5.1",
            "installed 2.5.2.0-vivo17b over 2.5.1",
            "version 256.300.1.1 unknown",
        )
        lines.forEach { assertEquals(it, cleaned(it)) }
    }

    @Test
    fun anAddressIsHiddenWhateverIsGluedToIt() {
        val lines = listOf(
            "host_192.168.1.23", "ip=192.168.1.23(wlan0)", "192.168.1.23-dhcp", "192.168.1.23.5555", "wlan0192.168.1.23",
            "192.168.1.23-eth0", "from 10.0.0.7(x)", "lo ABC 192.168.1.23(x)",
        )
        lines.forEach { assertFalse("$it -> ${cleaned(it)}", cleaned(it).contains("192.168.1.23") || cleaned(it).contains("10.0.0.7")) }
    }

    @Test
    fun theVersionShapesAreNarrowNotWide() {
        // A shape is only protected when it looks like a version: other words in front of the same numbers are an address.
        assertFalse(cleaned("MagicOS 8.0.0.168(C432E5R4P2)").contains("8.0.0.168"))
        assertFalse(cleaned("host_8.0.0.168(x)").contains("8.0.0.168"))
        assertFalse(cleaned("12.0.0.168-a17").contains("12.0.0.168"))
    }

    @Test
    fun realAddressesStillGo() {
        assertEquals("connect <ip:private>:5555 failed", cleaned("connect 192.168.1.23:5555 failed"))
        assertEquals("gw <ip:private>, dns <ip:private>.", cleaned("gw 10.0.0.1, dns 172.16.254.3."))
        assertFalse(cleaned("peer fe80::1ff:fe23:4567:890a%wlan0 up").contains("fe80"))
        assertFalse(cleaned("addr 2001:db8::1 up").contains("2001:db8"))
        assertTrue(cleaned("loop 127.0.0.1 ok").contains("127.0.0.1"))
    }

    @Test
    fun measurementsAreNotPhoneNumbers() {
        val lines = listOf(
            "tail0=1234567890", "gap0=12345678", "uptime=1234567890", "delay=1234567", "pid=1234567", "ppid=7654321",
            "startedAt=1700000000000", "disarmedAt: 1700000000000", "elapsed=123456789ms",
        )
        lines.forEach { assertEquals(it, cleaned(it)) }
    }

    @Test
    fun aPidAfterTheWordPidAndASpaceIsNotAPhoneNumber() {
        listOf("copier service created (pid 1234567), ok", "pid 7654321 (audio session 5)", "watching Wi-Fi joins in the recorder (pid 12345678)")
            .forEach { assertEquals(it, cleaned(it)) }
        assertFalse(cleaned("pid 0541234567").contains("0541234567"))
        assertFalse(cleaned("pid 541-234-5678").contains("234-5678"))
        assertFalse(cleaned("rapid 5412345678").contains("5412345678"))
    }

    @Test
    fun theWholeNumberKeysExemptOnlyAWholeNumber() {
        assertFalse(cleaned("ppid=0541234567").contains("0541234567"))
        assertFalse(cleaned("uptime=541-234-5678").contains("234-5678"))
        assertFalse(cleaned("gap0=0123456789").contains("0123456789"))
        assertFalse(cleaned("tail0: 054 123 4567").contains("123 4567"))
        assertEquals("ppid=7654321 uptime=1234567890", cleaned("ppid=7654321 uptime=1234567890"))
    }

    @Test
    fun theAtKeysExemptOnlyAThirteenDigitEpoch() {
        assertEquals("startedAt=1700000000123", cleaned("startedAt=1700000000123"))
        assertFalse(cleaned("startedAt=170000000012").contains("170000000012"))
        assertFalse(cleaned("startedAt=17000000001234").contains("17000000001234"))
        assertFalse(cleaned("callerAt=0541234567").contains("0541234567"))
    }

    @Test
    fun aRealNumberIsStillHiddenNextToThoseKeys() {
        assertFalse(cleaned("pid=4242 caller +972541234567").contains("972541234567"))
        assertFalse(cleaned("uptime=1 number 054-123-4567").contains("123-4567"))
    }

    @Test
    fun theProcessListKeepsItsPidAndParentColumns() {
        val ps = """
            USER PID PPID STIME ARGS
            shell 1234567 7654321 10:12:34 app_process -Djava.class.path=/data/app/com.baba.callvault/base.apk /system/bin --nice-name=callvault
            shell 4242 1 10:12:35 setsid sh -c callvault
        """.trimIndent()

        val line = cleaned("recorder bring-up by x: before clearing leftovers, ${MicOpDiagnostics.recorderProcessLines(ps)}")

        assertTrue(line, line.contains("pid=1234567 ppid=7654321 stime=10:12:34"))
        assertTrue(line, line.contains("pid=4242 ppid=1 stime=10:12:35"))
    }

    @Test
    fun aLineThatIsNotAProcessRowIsLeftAsItCame() {
        assertEquals("shell abc 1 10:12 x", MicOpDiagnostics.labelProcessColumns("shell abc 1 10:12 x"))
    }

    /** Realistic always-on lines of the kinds the reviewer listed: nothing diagnostic is lost, nothing private is kept. */
    @Test
    fun realisticLinesKeepTheirDiagnosticsAndLoseTheirPrivateValues() {
        val keep = mapOf(
            "adbd restart gap0=2100 tail0=4500 uptime=86400123" to listOf("gap0=2100", "tail0=4500", "uptime=86400123"),
            "device rom=CPH2581_16.0.9.400(EX01) sdk=36" to listOf("CPH2581_16.0.9.400(EX01)"),
            "app 2.5.2.0-a17 vc=20722 started" to listOf("2.5.2.0-a17", "20722"),
            "arm pendingDisarm at startedAt=1700000000123 delay=30000" to listOf("startedAt=1700000000123", "delay=30000"),
            "daemon pid=31337 ppid=1 alive" to listOf("pid=31337", "ppid=1"),
            "mDNS 192.168.0.12:37123 adb-tls-connect" to listOf(":37123"),
        )
        keep.forEach { (line, mustSurvive) -> mustSurvive.forEach { assertTrue("'$it' lost from: ${cleaned(line)}", cleaned(line).contains(it)) } }
        val hide = listOf(
            "call from +972541234567 saved" to "972541234567",
            "saved 20261126_101234.123+0200_out_Dana Levi.m4a" to "Dana Levi",
            "host 192.168.0.12 reached" to "192.168.0.12",
            "tree content://com.android.externalstorage.documents/tree/primary%3ACallVault" to "primary%3ACallVault",
        )
        hide.forEach { (line, secret) -> assertFalse("'$secret' kept in: ${cleaned(line)}", cleaned(line).contains(secret)) }
    }

    private fun mainSource(path: String): String {
        val root = listOf(File("src/main/java/com/baba/callvault"), File("app/src/main/java/com/baba/callvault")).first { it.isDirectory }
        return File(root, path).readText()
    }

    @Test
    fun theLineIsCleanedOnceAndBeforeTheLockIsTaken() {
        // G12-A1: UsbDebuggingEvents (and the decisions file) write through AlwaysOnFile, which cleans on the writing thread,
        // before its lock: on cv-always-on for a main-thread caller.
        assertTrue(mainSource("integrations/adb/UsbDebuggingEvents.kt").contains("AlwaysOnFile(FILE_NAME, MAX_BYTES, "))
        val sink = mainSource("system/diagnostics/AlwaysOnFile.kt")
        val append = sink.substring(sink.indexOf("private fun appendNow(").also { assertTrue(it >= 0) })
        assertTrue(append.indexOf("AlwaysOnRedactor.clean(raw)") in 0 until append.indexOf("lockWithinFlush()"))
        // The callers do not clean a second time.
        assertFalse(mainSource("system/diagnostics/CallEndLog.kt").contains("AlwaysOnRedactor.clean"))
        assertFalse(mainSource("integrations/adb/TransportTimeline.kt").contains("AlwaysOnRedactor.clean"))
    }

    @Test
    fun theDaemonNeverWritesAnAlwaysOnFile() {
        // Documented and guarded by DaemonAlwaysOnSinkGuardTest: only app-side classes under server/ call a sink, so the app's salt
        // is the one salt in a report and one contact is one token.
        val allowed = File(listOf(File("src/test/resources/guards"), File("app/src/test/resources/guards")).first { it.isDirectory }, "DaemonAlwaysOnSink.txt").readLines()
            .filter { !it.startsWith("#") && it.isNotBlank() }.map { it.substringBefore(' ') }
        assertEquals(listOf("server/RecorderBackend.kt", "server/RecorderBinderProvider.kt", "server/RecorderConnection.kt", "server/RecorderServerLauncher.kt"), allowed.sorted())
    }
}
