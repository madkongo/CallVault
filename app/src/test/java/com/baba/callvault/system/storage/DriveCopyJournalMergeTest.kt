/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import com.baba.callvault.system.diagnostics.marker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review C145: the app and the :drive copier each write their own journal file (one writing process per file, so a trim
 * can never drop the other process's line); the report merges the two by their timestamp prefix.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveCopyJournalMergeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `merge interleaves the two files by timestamp`() {
        val app = "2026-11-20 10:00:00.000 app one\n2026-11-20 10:00:02.000 app two\n"
        val copier = "2026-11-20 10:00:01.000 [:drive] copier one\n2026-11-20 10:00:03.000 [:drive] copier two\n"

        val merged = DriveCopyJournal.merge(app, copier)

        assertEquals(
            "2026-11-20 10:00:00.000 app one\n2026-11-20 10:00:01.000 [:drive] copier one\n" +
                "2026-11-20 10:00:02.000 app two\n2026-11-20 10:00:03.000 [:drive] copier two\n",
            merged,
        )
    }

    @Test
    fun `a line without a timestamp stays with the line before it`() {
        val app = "2026-11-20 10:00:00.000 app one\ncontinued\n2026-11-20 10:00:05.000 app two\n"
        val copier = "2026-11-20 10:00:01.000 [:drive] copier\n"

        val merged = DriveCopyJournal.merge(app, copier)

        assertEquals(
            "2026-11-20 10:00:00.000 app one\ncontinued\n2026-11-20 10:00:01.000 [:drive] copier\n2026-11-20 10:00:05.000 app two\n",
            merged,
        )
    }

    @Test
    fun `one file missing or empty gives the other unchanged, both missing gives null`() {
        val only = "2026-11-20 10:00:00.000 only\n"
        assertEquals(only, DriveCopyJournal.merge(only, null))
        assertEquals(only, DriveCopyJournal.merge(null, only))
        assertEquals(only, DriveCopyJournal.merge("", only))
        assertNull(DriveCopyJournal.merge(null, null))
        assertNull(DriveCopyJournal.merge("", ""))
    }

    @Test
    fun `the copier writes its own file and the app never touches it`() {
        File(context.filesDir, "drive_copy_journal.txt").delete()
        File(context.filesDir, "drive_copy_journal_copier.txt").delete()

        DriveCopyJournal.record(context, marker(71001))
        DriveCopyJournal.record(context, marker(71002), fromCopier = true)

        val appFile = File(context.filesDir, "drive_copy_journal.txt").readText()
        val copierFile = File(context.filesDir, "drive_copy_journal_copier.txt").readText()
        assertTrue(appFile, appFile.contains(" 71001") && !appFile.contains("71002"))
        assertTrue(copierFile, copierFile.contains("[:drive] 71002") && !copierFile.contains("71001"))
        val report = DriveCopyJournal.readForReport(context)!!
        assertTrue(report, report.indexOf("71001") in 0 until report.indexOf("71002"))
    }

    @Test
    fun `a trim in the app can never drop a copier line`() {
        File(context.filesDir, "drive_copy_journal.txt").delete()
        File(context.filesDir, "drive_copy_journal_copier.txt").delete()
        DriveCopyJournal.record(context, marker(71003), fromCopier = true)

        // Every line is at least 24 bytes of stamp, so this many lines is over the cap by half again.
        repeat(DriveCopyJournal.MAX_BYTES_PER_FILE / 16 + 20) { DriveCopyJournal.record(context, marker(71004)) }

        assertTrue(File(context.filesDir, "drive_copy_journal.txt").length() <= DriveCopyJournal.MAX_BYTES_PER_FILE)
        assertTrue(DriveCopyJournal.readForReport(context)!!.contains("71003"))
    }
}
