/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.db.RepairSupersededEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #157: the storage line's count is what the sweep leaves alone for want of proof, counted from the catalogue as the sweep reads it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnprovenCountTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()

    @Before
    fun clean_up_is_on() {
        // The count is written only while retention or the cap is on, as the sweep writes it.
        AppPreferences(context).setRetentionLocalDays(30)
    }

    @After
    fun clean_up_off() {
        AppPreferences(context).setRetentionLocalDays(0)
    }

    private val builtIn = "20240101_101010.000+0200_in_0501111111.ogg"

    private fun row(name: String, origin: RecordingOrigin, size: Long = 100L) =
        RecordingEntry(name, localUri = "content://x/$name", localSizeBytes = size, lastModified = 5L, origin = origin)

    @Test
    fun `the count is exactly what the sweep would leave alone, an import and an own recording excluded`() {
        val rows = listOf(
            row("a.ogg", RecordingOrigin.FOUND), row("b.ogg", RecordingOrigin.DRIVE_SEEN), row("Recording_20240305_142210.m4a", RecordingOrigin.LEGACY),
            row(builtIn, RecordingOrigin.LEGACY), row("merged.m4a", RecordingOrigin.FOUND), row("c.ogg", RecordingOrigin.RECORDED),
            row("20260804_101010.123+0300_import_Standup.m4a", RecordingOrigin.FOUND),
        )

        val names = UnprovenCount.leftAlone(rows, mergedNames = setOf("merged.m4a")).map { it.displayName }

        assertEquals(setOf("a.ogg", "b.ogg", "Recording_20240305_142210.m4a"), names.toSet())
    }

    @Test
    fun `only FOUND, DRIVE_SEEN and unproven LEGACY rows are counted`() {
        fun counted(name: String, origin: RecordingOrigin) = UnprovenCount.isCounted(row(name, origin), emptySet())
        assertEquals(true, counted("a.ogg", RecordingOrigin.FOUND))
        assertEquals(true, counted("a.ogg", RecordingOrigin.DRIVE_SEEN))
        assertEquals(true, counted("a.ogg", RecordingOrigin.LEGACY))
        assertEquals(false, counted(builtIn, RecordingOrigin.LEGACY))
        assertEquals(false, counted("a.ogg", RecordingOrigin.UNKNOWN))
        assertEquals(false, counted("20260804_101010.123+0300_import_Standup.m4a", RecordingOrigin.IMPORTED))
        assertEquals(false, counted("a.ogg", RecordingOrigin.RECORDED))
        assertEquals("a CONFIRMED row from a later build is proven, so not counted", false, counted("a.ogg", RecordingOrigin.CONFIRMED))
    }

    @Test
    fun `the count the sweep records is files and phone bytes, and a Drive-only row adds no bytes`(): Unit = runBlocking {
        dao.upsert(row("found.ogg", RecordingOrigin.FOUND, 100L))
        dao.upsert(row("seen.ogg", RecordingOrigin.DRIVE_SEEN, 200L).copy(localUri = null, localSizeBytes = null, driveUri = "content://d/seen", driveSizeBytes = 9_000L))
        dao.upsert(row("Recording_20240305_142210.m4a", RecordingOrigin.LEGACY, 400L))
        dao.upsert(row("pending.ogg", RecordingOrigin.UNKNOWN, 1_000L))
        dao.upsert(row("20260804_101010.123+0300_import_Standup.m4a", RecordingOrigin.IMPORTED, 2_000L))
        dao.upsert(row("own.ogg", RecordingOrigin.RECORDED, 4_000L))

        UnprovenCount.recordCurrent(context)

        assertEquals(UnprovenKept.Counts(3, 500L), UnprovenKept.read(context))
    }

    @Test
    fun `trashed and superseded rows are left out, as the sweep leaves them`(): Unit = runBlocking {
        dao.upsert(row("kept.ogg", RecordingOrigin.FOUND))
        dao.upsert(row("trashed.ogg", RecordingOrigin.FOUND))
        dao.upsert(row("original.ogg", RecordingOrigin.FOUND))
        RecordingDatabase.get(context).repairDao().upsertSuperseded(RepairSupersededEntry("original.ogg", null, null, null, null, "fixed.ogg", "id", at = 1L))
        TranscriptDatabase.get(context).trashDao().put(trashEntry("trashed.ogg"))

        UnprovenCount.recordCurrent(context)

        assertEquals(1, UnprovenKept.read(context)!!.files)
    }

    private fun trashEntry(name: String) = com.baba.callvault.data.transcripts.db.TrashEntry(
        displayName = name, kind = com.baba.callvault.data.transcripts.db.TrashKind.RECORDING, state = com.baba.callvault.data.transcripts.db.TrashState.IN_TRASH,
        hidesName = true, trashedAt = 1L, keepDays = 30, localPlacement = com.baba.callvault.data.transcripts.db.LocalPlacement.MARKED,
        origLocalUri = "content://x/$name", localParentUri = null, trashLocalUri = null, localSize = 100L, localModified = 1L, driveUri = null,
        driveSize = null, driveModified = null, sidecarUris = "", catalogJson = null, label = null, appKey = null, durationMs = null, bytes = 100L, lastTryAt = 0L,
    )

    @Test
    fun `with retention and the cap both off the count written is zero, as the sweep writes it`(): Unit = runBlocking {
        val prefs = AppPreferences(context)
        prefs.setRetentionLocalDays(0); prefs.setRetentionDriveDays(0); prefs.setStorageCapBytes(0L)
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND))
        UnprovenKept.record(context, 5, 5L)

        UnprovenCount.recordCurrent(context)

        assertEquals(UnprovenKept.Counts(0, 0L), UnprovenKept.read(context))
    }

    @Test
    fun `a catalogue that cannot be read leaves the last count in place`(): Unit = runBlocking {
        UnprovenKept.record(context, 7, 70L)
        io.mockk.mockkObject(com.baba.callvault.data.recordings.RecordingCatalog)
        io.mockk.coEvery { com.baba.callvault.data.recordings.RecordingCatalog.allOrNull(any()) } returns null
        try {
            UnprovenCount.recordCurrent(context)
        } finally {
            io.mockk.unmockkAll()
        }
        assertEquals(UnprovenKept.Counts(7, 70L), UnprovenKept.read(context))
    }

    // ---- a refresh that does not happen is told in the always-on log, with its reason (BabApps #157)

    private fun told(block: suspend () -> Unit): List<String> {
        val lines = mutableListOf<String>()
        io.mockk.mockkObject(com.baba.callvault.system.diagnostics.CallEndLog)
        io.mockk.every { com.baba.callvault.system.diagnostics.CallEndLog.record(any(), any()) } answers { lines += secondArg<com.baba.callvault.utils.safelog.SafeLine>().render() }
        try {
            runBlocking { block() }
        } finally {
            io.mockk.unmockkAll()
        }
        return lines
    }

    @Test
    fun `a refresh that works tells nothing`() {
        val lines = told { UnprovenCount.recordCurrent(context) }

        assertEquals(emptyList<String>(), lines)
    }

    @Test
    fun `merged names that cannot be read are told with the reason, and the last count stays`(): Unit = runBlocking {
        UnprovenKept.record(context, 7, 70L)
        val lines = told {
            io.mockk.mockkObject(com.baba.callvault.data.recordings.RecordingCatalog)
            io.mockk.coEvery { com.baba.callvault.data.recordings.RecordingCatalog.mergedNamesOrNull(any()) } returns null
            UnprovenCount.recordCurrent(context)
        }

        assertEquals(1, lines.size)
        assertTrue(lines.toString(), lines.single().startsWith("retention: the count of files left alone was not refreshed (MERGED_NAMES_UNREADABLE)"))
        assertEquals(UnprovenKept.Counts(7, 70L), UnprovenKept.read(context))
    }

    @Test
    fun `a catalogue that cannot be read is told with the reason`() {
        val lines = told {
            io.mockk.mockkObject(com.baba.callvault.data.recordings.RecordingCatalog)
            io.mockk.coEvery { com.baba.callvault.data.recordings.RecordingCatalog.allOrNull(any()) } returns null
            UnprovenCount.recordCurrent(context)
        }

        assertEquals(1, lines.size)
        assertTrue(lines.toString(), lines.single().startsWith("retention: the count of files left alone was not refreshed (CATALOGUE_UNREADABLE)"))
    }

    @Test
    fun `a trash that cannot be read is told with the reason`() {
        val lines = told {
            io.mockk.mockkObject(com.baba.callvault.data.trash.TrashedKeys)
            io.mockk.coEvery { com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(any()) } returns null
            UnprovenCount.recordCurrent(context)
        }

        assertEquals(1, lines.size)
        assertTrue(lines.toString(), lines.single().startsWith("retention: the count of files left alone was not refreshed (TRASH_UNREADABLE)"))
    }

    @Test
    fun `a refresh that fails is told with the failure class`() {
        val lines = told {
            io.mockk.mockkObject(com.baba.callvault.data.recordings.RecordingCatalog)
            io.mockk.coEvery { com.baba.callvault.data.recordings.RecordingCatalog.mergedNamesOrNull(any()) } throws IllegalStateException("boom")
            UnprovenCount.recordCurrent(context)
        }

        assertEquals(1, lines.size)
        assertTrue(lines.toString(), lines.single().startsWith("retention: the count of files left alone could not be refreshed ("))
        assertTrue(lines.toString(), "IllegalStateException" in lines.single())
    }

    @Test
    fun `a count that cannot be written is told`() {
        val lines = told {
            io.mockk.mockkObject(RecordingDatabase.Companion)
            io.mockk.every { RecordingDatabase.get(any()) } throws IllegalStateException("database is locked")
            UnprovenKept.record(context, 1, 1L)
        }

        assertEquals(1, lines.size)
        assertTrue(lines.toString(), lines.single().startsWith("retention: the count of files left alone could not be written ("))
    }
}
