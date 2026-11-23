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
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        SetupJournal.record("CV:AdbPairing", line("first run line"))
        SetupJournal.markSetupSucceeded()

        SetupJournal.record("CV:AdbPairing", line("lost pairing, before any screen"))
        assertFalse(SetupJournal.readForReport()!!.contains("before any screen"))

        // The screens are showing with no recorder connected: the same call the setup screen wrapper makes.
        if (SetupJournal.mayReopen(recorderConnected = false)) SetupJournal.reopenForNewSetup("the Permissions screen is showing")
        SetupJournal.record("CV:AdbPairing", line("pairing attempt after reopen"))

        val report = SetupJournal.readForReport()!!
        assertTrue(report, report.contains("first run line"))
        assertTrue(report, report.contains("pairing attempt after reopen"))
        assertTrue(report, report.contains("setup needed again (the Permissions screen is showing)"))
    }

    @Test
    fun a_connected_recorder_does_not_reopen_the_journal() {
        SetupJournal.markSetupSucceeded()
        if (SetupJournal.mayReopen(recorderConnected = true)) SetupJournal.reopenForNewSetup("never")
        SetupJournal.record("CV:AdbPairing", line("after a healthy connection"))
        assertFalse(SetupJournal.readForReport()!!.contains("after a healthy connection"))
    }

    @Test
    fun a_reopened_journal_stays_reopened_across_a_restart_and_a_later_success_seals_it_again() {
        SetupJournal.markSetupSucceeded()
        SetupJournal.reopenForNewSetup("the Wizard screen is showing")
        SetupJournal.init(app) // the process restarted
        SetupJournal.record("CV:AdbPairing", line("written after restart"))
        assertTrue(SetupJournal.readForReport()!!.contains("written after restart"))

        SetupJournal.markSetupSucceeded()
        SetupJournal.record("CV:AdbPairing", line("after the second success"))
        assertFalse(SetupJournal.readForReport()!!.contains("after the second success"))
    }
}
