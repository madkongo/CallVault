/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.diagnostics.battery.BatteryUseCollector
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.Redaction
import com.baba.callvault.utils.SetupJournal
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines
import com.baba.callvault.utils.safelog.templates.DecisionLines
import com.baba.callvault.utils.storeRawForTest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-B0 through the real wiring: the four always-on sinks, AppLogger's own redaction, and the export pass that
 * re-cleans files written before the fix (design §3.8; brief correction 5). Each new bypass from the security rounds is
 * in [line]; none may reach a stored file or the report.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RedactionSinksTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private val secrets = listOf("8997201234567890123", "٤٥٥", "4557278", "aa:bb:cc:dd:ee:ff", "Kfir", "Sara", "Cohen", "R58M123ABCD")
    private val line = "iccid 8997201234567890123 from ٠٥٤-٤٥٥-٧٢٧٨ and 054‏-455-7278 bssid aa:bb:cc:dd:ee:ff " +
        "host http://Kfir.local:5555 svc adb-R58M123ABCD-AbCdEf._adb-tls-connect._tcp at /storage/emulated/0/Sara Cohen/x.ogg"

    @After
    fun clearHook() {
        Redaction.faultHook = null
    }

    private fun assertNoSecret(where: String, text: String?) {
        val t = text.orEmpty()
        assertTrue("$where stored nothing", t.isNotBlank())
        secrets.forEach { assertFalse("$where kept '$it': $t", t.contains(it)) }
    }

    @Test
    fun everyAlwaysOnSinkDropsTheNewBypasses() {
        File(app.filesDir, "usb_debugging_events.txt").delete()
        for (typed in listOf(rawSkeletonLine(line), rawSystemLine(line))) {
            UsbDebuggingEvents.record(app, typed)
            TransportTimeline.event(app, typed)
            CallEndLog.record(app, typed)
        }
        assertNoSecret("always-on file", UsbDebuggingEvents.readForReport(app))
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
        SetupJournal.clear()
        SetupJournal.storeRawForTest("CV:SetupReport", "2026-11-26 10:12:34.123 [I] CV:SetupReport: $line")
        assertNoSecret("SetupJournal", SetupJournal.readForReport())
    }

    @Test
    fun appLoggerRedactionUsesTheSameRules() {
        assertNoSecret("AppLogger.redactForReport", AppLogger.redactForReport(line))
    }

    @Test
    fun aRedactorFaultWithholdsTheLineInTheSink() {
        File(app.filesDir, "usb_debugging_events.txt").delete()
        Redaction.faultHook = { _, _ -> throw IllegalStateException() }
        // The leaky sample reaches the sink only as a skeleton, whose own cleaning fails closed first; a typed line then fails closed in the sink.
        UsbDebuggingEvents.record(app, rawSkeletonLine("size=12 Dana=0544557278"))
        UsbDebuggingEvents.record(app, rawSystemLine("size=12 Dana=0544557278"))
        UsbDebuggingEvents.record(app, SafeLine.of(DecisionLines.VOIP_OUTCOME_MASTER_SWITCH_OFF, Arg.flag(false), Arg.bytes(12L)))
        val stored = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertTrue(stored, stored.contains("[line withheld: redactor error IllegalStateException] keys="))
        assertTrue(stored, stored.contains("keys=recorded,size"))
        assertFalse(stored, stored.contains("0544557278"))
        assertFalse(stored, stored.contains("Dana"))
    }

    @Test
    fun theExportReCleansAnAlwaysOnFileWrittenBeforeTheFix() {
        // A file from 2.5.1 holds what the old redactor let through.
        File(app.filesDir, "usb_debugging_events.txt").writeText("2026-11-20 10:00:00.000 $line\n")
        val report = runBlocking {
            AppLogger.buildShareableReport(app) {
                BatteryUseCollector.section(BatteryUseCollector.Fetched(null, "not read in this test"), "com.baba.callvault", 10234, null)
            }
        }!!.readText()
        assertTrue(report, report.contains("--- USB debugging switched off (always on) ---"))
        secrets.forEach { assertFalse("the report kept '$it'", report.contains(it)) }
        // Our own stamp at the start of the line survives the re-clean.
        assertTrue(report, report.contains("2026-11-20 10:00:00.000 iccid [id]"))
        File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    @Test
    fun aSafeNameSurvivesTheSink() {
        File(app.filesDir, "usb_debugging_events.txt").delete()
        CallEndLog.record(app, SafeLine.of(CallEndLines.PROBE_START, Arg.code(ProbePathSample.carrier), Arg.recording("20261110_101010.000+0200_in_Sara Cohen.ogg")))
        val stored = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertTrue(stored, stored.contains("call: end-of-call duration probe start (carrier): stamp=20261110101010000.ogg dir=in"))
        assertFalse(stored, stored.contains("Sara") || stored.contains("Cohen"))
        assertEquals("stamp=20261110101010000.ogg dir=in", CallEndLog.safeName("20261110_101010.000+0200_in_Sara Cohen.ogg"))
        assertEquals(1, stored.lines().count { it.isNotBlank() })
    }

    @Test
    fun theLogSaltIsReadNeverCreated() {
        // Kotlin r2 L2: a key's salt is only read; a process such as :drive must never write a salt of its own.
        val prefs = app.getSharedPreferences("callvault_prefs", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertEquals("", AppLogger.logSaltOf(app))
        assertFalse(prefs.contains("log_pseudonym_salt"))
        val salt = com.baba.callvault.data.AppPreferences(app).getLogPseudonymSalt()
        assertEquals(salt, AppLogger.logSaltOf(app))
    }

    @Test
    fun theScrcpyDigestPrefixSurvives() {
        // Kotlin r2 L1: 10 hex, short of the 12-hex bare MAC rule and the 16-hex id rule.
        val line = "SHA-256 mismatch: expected=0a1b2c3d4e actual=9f8e7d6c5b"
        assertEquals(line, AppLogger.redactForReport(line))
    }
}
