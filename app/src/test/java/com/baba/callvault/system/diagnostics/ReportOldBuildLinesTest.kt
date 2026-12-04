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

    private val old = "2026-11-26 21:10:22.719 [W] CV:MicPrivacy: cv-mic-privacy-read threw android.os.DeadObjectException: null"

    @Test
    fun anUnstampedLineIsStrictAndAStampedOneKeepsItsMessage() {
        log.apply { parentFile?.mkdirs() }.writeText(
            listOf(
                "2026-10-31 13:26:42.235 [I] CV:RecorderLauncher: Attempt 1: launching recorder daemon. apk=$apk",
                "2026-11-24 10:07:55.539 [I] CV:AdbShell: Trying 127.0.0.1:39917 (budget 8000ms)",
                old,
                "2026-11-26 21:11:00.000 [W] CV:Old: threw SQLiteException: near \"x\": syntax error",
                "  while compiling: SELECT display_name='Sara Cohen' FROM t",
                "\tat a.b.C.d(C.java:1)",
                "2026-11-27 10:26:29.523 event: before clearing leftovers, u0_a311 7296 1155 10:21:55 com.baba.callvault",
                "2026-12-04 10:00:00.000 r2 [W] CV:New: Clip failed threw IllegalStateException: recorder not bound for 'Sara Cohen'; kept going",
                "2026-12-04 10:00:01.000 r2 [W] CV:New: Trying 127.0.0.1:39917 again",
                "2026-12-04 10:00:02.000 r2 [W] CV:New: threw SQLiteException: near \"x\": syntax error",
                "  while compiling: SELECT display_name='Sara Cohen' FROM t",
            ).joinToString("\n", postfix = "\n"),
        )
        RecorderConnection.onBinderReceived(Recorder(arrayOf(
            "2026-11-17 17:30:00.500 [:drive] reply could not be sent: TransactionTooLargeException: data parcel size 1237780 bytes; app=$apk",
            "2026-12-04 10:00:03.000 r2 [I] CV:Recorder: host line threw IllegalStateException: still here",
        )))
        val report = report()
        // Older lines: strict.
        assertTrue(report, report.contains("CV:RecorderLauncher: Attempt 1: launching recorder daemon. apk="))
        assertTrue(report, report.contains("CV:AdbShell: Trying 127.0.0.1:[port] (budget 8000ms)"))
        assertTrue(report, report.contains("threw android.os.DeadObjectException: [message]"))
        assertTrue(report, report.contains("before clearing leftovers, u0_a311 "))
        assertTrue(report, report.contains("TransactionTooLargeException: [message]"))
        // The continuation of an older entry is strict as its first line is.
        assertTrue(report, report.contains("\n  [message]\n"))
        // Current lines: message kept, quoted span cut, port kept; the continuation line is cleaned like the first.
        assertTrue(report, report.contains("r2 [W] CV:New: Clip failed threw IllegalStateException: recorder not bound for [text]; kept going"))
        assertTrue(report, report.contains("CV:New: Trying 127.0.0.1:39917 again"))
        assertTrue(report, report.contains("while compiling: SELECT display_name=[text] FROM t"))
        assertTrue(report, report.contains("CV:Recorder: host line threw IllegalStateException: still here"))
        listOf("/data/app", "pNRqn9i7", "Sara", "data parcel size", "u0_a[PHONE_REDACTED]").forEach {
            assertFalse("the report kept '$it'", report.contains(it))
        }
    }

    @Test
    fun theLoggerStampsEveryLineItWritesWithThisGeneration() {
        AppLogger.setRingEnabled(true)
        try {
            AppLogger.drainRing()
            AppLogger.i("CV:Stamp", "hello")
            val line = AppLogger.drainRing().single { it.contains("CV:Stamp") }
            assertTrue(line, line.substring(23).startsWith(" r${com.baba.callvault.utils.RedactorGeneration.CURRENT} [I] CV:Stamp: hello"))
            assertTrue(com.baba.callvault.utils.RedactorGeneration.isStamped(line))
        } finally {
            AppLogger.setRingEnabled(false)
        }
    }

    @Test
    fun theCrashJournalIsStrictPerEntryByItsOwnStamp() {
        val file = java.io.File(app.filesDir, CrashJournal.FILE_NAME)
        file.writeText(
            "2026-11-01 10:00:00.000 crash pid=1 process=x thread=main\njava.lang.IllegalStateException: no contact named Sara Cohen\n  at a.B.c(B.java:1)\n\n" +
                "2026-12-04 10:00:00.000 r2 crash pid=2 process=x thread=main\njava.io.FileNotFoundException: ENOENT (errno 2)\n  at a.B.c(B.java:1)\n\n",
        )
        try {
            val report = report()
            assertFalse(report, report.contains("Sara"))
            assertTrue(report, report.contains("java.lang.IllegalStateException: [message]"))
            assertTrue(report, report.contains("java.io.FileNotFoundException: ENOENT (errno 2)"))
        } finally {
            file.delete()
        }
    }
}
