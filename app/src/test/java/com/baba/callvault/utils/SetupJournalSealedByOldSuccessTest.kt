/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * BabApps item 92, through the real file and the real call sequence (not just the helpers): a recorder connected once
 * (a Shizuku success weeks ago) and sealed the journal; the phone later lost its pairing and the setup screens show again.
 * Before the port the journal then recorded no setup lines at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupJournalSealedByOldSuccessTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun fresh() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    @After fun clean() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    private fun line(msg: String) = "2026-11-15 12:00:00.000 [I] CV:AdbPairing: $msg"

    @Test
    fun a_sealed_journal_records_nothing_until_a_setup_screen_reopens_it() {
        SetupJournal.storeRawForTest("CV:AdbPairing", line("first run line"))
        SetupJournal.markSetupSucceeded()

        SetupJournal.storeRawForTest("CV:AdbPairing", line("lost pairing, before any screen"))
        assertFalse(SetupJournal.readForReport()!!.contains("before any screen"))

        // The screens are showing with no recorder connected: the same call the setup screen wrapper makes.
        if (SetupJournal.mayReopen(recorderConnected = false)) SetupJournal.reopenForNewSetup(SafeLine.of(SetupLines.REOPEN_PERMISSIONS))
        SetupJournal.storeRawForTest("CV:AdbPairing", line("pairing attempt after reopen"))

        val report = SetupJournal.readForReport()!!
        assertTrue(report, report.contains("first run line"))
        assertTrue(report, report.contains("pairing attempt after reopen"))
        assertTrue(report, report.contains("setup needed again (the Permissions screen is showing)"))
    }

    @Test
    fun a_connected_recorder_does_not_reopen_the_journal() {
        SetupJournal.markSetupSucceeded()
        if (SetupJournal.mayReopen(recorderConnected = true)) SetupJournal.reopenForNewSetup(SafeLine.of(SetupLines.REOPEN_OTHER))
        SetupJournal.storeRawForTest("CV:AdbPairing", line("after a healthy connection"))
        assertFalse(SetupJournal.readForReport()!!.contains("after a healthy connection"))
    }

    @Test
    fun a_reopened_journal_stays_reopened_across_a_restart_and_a_later_success_seals_it_again() {
        SetupJournal.markSetupSucceeded()
        SetupJournal.reopenForNewSetup(SafeLine.of(SetupLines.REOPEN_WIZARD))
        SetupJournal.init(app) // the process restarted
        SetupJournal.storeRawForTest("CV:AdbPairing", line("written after restart"))
        assertTrue(SetupJournal.readForReport()!!.contains("written after restart"))

        SetupJournal.markSetupSucceeded()
        SetupJournal.storeRawForTest("CV:AdbPairing", line("after the second success"))
        assertFalse(SetupJournal.readForReport()!!.contains("after the second success"))
    }

    @Test
    fun a_reopen_rewrites_the_file_through_a_temp_file_and_leaves_none_behind() {
        repeat(600) { SetupJournal.storeRawForTest("CV:AdbPairing", line("padding line number $it with some more text to grow the file ".repeat(2))) }
        SetupJournal.markSetupSucceeded()
        SetupJournal.reopenForNewSetup(SafeLine.of(SetupLines.REOPEN_WIZARD))
        assertTrue(File(app.filesDir, "setup-journal.log").length() < SetupJournal.REOPEN_KEEP_BYTES + 512)
        assertFalse(app.filesDir.listFiles().orEmpty().any { it.name.startsWith("setup-journal") && it.name.endsWith(".tmp") })
    }

    @Test
    fun concurrent_writers_a_seal_and_a_reopen_never_lose_the_file_or_its_lines() {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 4).map { t ->
                pool.submit { repeat(200) { i -> SetupJournal.storeRawForTest("CV:AdbPairing", line("t$t line $i")) } }
            }
            repeat(20) { SetupJournal.markSetupSucceeded(); SetupJournal.reopenForNewSetup(SafeLine.of(SetupLines.REOPEN_OTHER)) }
            tasks.forEach { it.get() }
        } finally { pool.shutdown() }
        val text = SetupJournal.readForReport()!!
        // Every line in the file is whole: nothing torn between two writers.
        // A redactor failure is a real bug: it fails by name, never as "a foreign line".
        text.lines().filter { it.startsWith(Redaction.WITHHELD_PREFIX) }.forEach { fail("the redactor withheld a journal line: $it") }
        // Any WELL-FORMED journal line is fine (a marker, a repeat note, or `time [L] CV:Tag: message`, which another test's leftover
        // thread may legitimately add); a TORN line is not.
        val whole = Regex("""^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} \[[VDIWE]\] CV:\w+: .*""")
        text.lines().filter { it.isNotBlank() }.forEach {
            assertTrue(it, it.startsWith("===") || it.startsWith("(…") || whole.matches(it))
        }
        // The writers' own lines are whole: every `t<n> line <i>` that is there ends with its number, not cut in half.
        Regex("""t\d line (\S*)""").findAll(text).forEach { assertTrue(it.value, it.groupValues[1].matches(Regex("""\d{1,3}"""))) }
    }

    @Test
    fun the_serial_part_of_an_adb_service_name_is_redacted_in_the_journal() {
        SetupJournal.storeRawForTest("CV:AdbMdns", line("onServiceFound adb-R5CT123ABCD-x7Kq9z (_adb-tls-pairing._tcp.); resolving"))
        val text = SetupJournal.readForReport()!!
        assertFalse(text, text.contains("R5CT123ABCD"))
        assertTrue(text, text.contains("adb-[SERIAL]-x7Kq9z"))
    }
}
