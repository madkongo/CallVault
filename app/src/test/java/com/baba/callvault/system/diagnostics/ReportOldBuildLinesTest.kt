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
 * BabApps #518 through the real [AppLogger.buildShareableReport]: the debug log and the recorder's lines were written by
 * OLDER builds (shapes copied from the OP9 report of 2026-12-04). The export cleans every one of them with the current
 * redactor; a uid stays a uid; an exception's class stays, its message goes; the crash journal keeps its messages.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportOldBuildLinesTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val apk = "/data/app/~~pNRqn9i7pWIPIZ4JZAKeAQ==/com.baba.callvault-6s89TJXKSAk32C_aPNThNw==/base.apk"

    private class Recorder(private var lines: Array<String>) : IRecorderService.Default() {
        override fun drainDiagnostics(): Array<String> = lines.also { lines = emptyArray() }
    }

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
    fun linesFromOlderBuildsComeOutCleanAndAUidStaysAUid() {
        log.apply { parentFile?.mkdirs() }.writeText(
            listOf(
                "2026-10-31 13:26:42.235 [I] CV:RecorderLauncher: Attempt 1: launching recorder daemon. apk=$apk",
                "2026-11-24 10:07:55.539 [I] CV:AdbShell: Trying 127.0.0.1:39917 (budget 8000ms)",
                "2026-11-26 21:10:22.719 [W] CV:MicPrivacy: cv-mic-privacy-read threw android.os.DeadObjectException: null",
                "2026-11-27 10:26:29.523 event: before clearing leftovers, u0_a311 7296 1155 10:21:55 com.baba.callvault | shell 13533 12268 sh -c 'CLASSPATH=$apk exec app_process'",
            ).joinToString("\n", postfix = "\n"),
        )
        RecorderConnection.onBinderReceived(Recorder(arrayOf("2026-11-17 17:30:00.500 [:drive] reply could not be sent: TransactionTooLargeException: data parcel size 1237780 bytes; app=$apk")))
        val report = report()
        assertTrue(report, report.contains("CV:RecorderLauncher: Attempt 1: launching recorder daemon. apk="))
        assertTrue(report, report.contains("CV:AdbShell: Trying 127.0.0.1:[port] (budget 8000ms)"))
        assertTrue(report, report.contains("threw android.os.DeadObjectException: [message]"))
        assertTrue(report, report.contains("before clearing leftovers, u0_a311 "))
        assertTrue(report, report.contains("TransactionTooLargeException: [message]"))
        listOf("/data/app", "pNRqn9i7", "39917", "data parcel size", "u0_a[PHONE_REDACTED]").forEach {
            assertFalse("the report kept '$it'", report.contains(it))
        }
    }
}
