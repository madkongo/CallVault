/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.diagnostics.battery.BatteryUseCollector
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.DebugLogFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager

/**
 * G12-B (design W3-G12 §3.3 and §3.9, N2-090, N2-150): our own sections of the debug report (the app's debug log, the
 * recorder's ring, the exit record's free text) go through the export redactor, so a LAN address, a MAC and a `.local`
 * host never reach the report; versions, pids and the loopback address stay readable. Through the real
 * [AppLogger.buildShareableReport].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportHostScrubTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private val leaks = listOf("192.168.1.23", "aa:bb:cc:11:22:33", "kfirs-phone", "10.0.2.15", "AA:BB:CC:44:55:66", "Saras-Pixel")
    private val keep = listOf("ROM 16.0.9.400", "pid 4242", "127.0.0.1")

    private class Recorder(private var lines: Array<String>) : IRecorderService.Default() {
        override fun drainDiagnostics(): Array<String> = lines.also { lines = emptyArray() }
    }

    /** AppLogger's own debug-log file, as the report reads it (private; set by AppLogger.init in a real start). */
    private val logField = AppLogger::class.java.getDeclaredField("logFile").apply { isAccessible = true }
    private val originalLog = logField.get(AppLogger)
    private val log = DebugLogFile.location(app).also { logField.set(AppLogger, it) }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        log.delete()
        logField.set(AppLogger, originalLog)
    }

    private fun report(): String = runBlocking {
        AppLogger.buildShareableReport(app) {
            BatteryUseCollector.section(BatteryUseCollector.Fetched(null, "not read in this test"), app.packageName, app.applicationInfo.uid, null)
        }
    }!!.readText()

    @Test
    fun theDebugLogAndTheRecordersLinesAreHostScrubbedAtExport() {
        log.apply { parentFile?.mkdirs() }.writeText(
            "2026-11-28 10:00:00.000 [I] CV:Test: joined 192.168.1.23 mac aa:bb:cc:11:22:33 host kfirs-phone.local ROM 16.0.9.400 pid 4242 via 127.0.0.1\n",
        )
        RecorderConnection.onBinderReceived(Recorder(
            arrayOf("2026-11-28 10:00:01.000 [I] CV:Recorder: peer 10.0.2.15 bssid AA:BB:CC:44:55:66 Saras-Pixel.local pid 4242"),
        ))
        val report = report()
        assertTrue(report, report.contains("CV:Test: joined"))
        assertTrue(report, report.contains("CV:Recorder: peer"))
        leaks.forEach { assertFalse("the report kept '$it'", report.contains(it)) }
        keep.forEach { assertTrue("the report lost '$it'", report.contains(it)) }
    }

    @Test
    fun theExitRecordsFreeTextIsCleanedToo() {
        val am = app.getSystemService(ActivityManager::class.java)
        shadowOf(am).addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(app.packageName).setPid(4242).setReason(ApplicationExitInfo.REASON_ANR)
                .setTimestamp(1_764_324_000_000L).setDescription("Input dispatching timed out near 192.168.1.23 kfirs-phone.local")
                .build(),
        )
        val report = report()
        assertTrue(report, report.contains("pid=4242"))
        assertTrue(report, report.contains("Input dispatching timed out near"))
        listOf("192.168.1.23", "kfirs-phone").forEach { assertFalse("the report kept '$it'", report.contains(it)) }
    }
}
