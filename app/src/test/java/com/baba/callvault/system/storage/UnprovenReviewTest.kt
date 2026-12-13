package com.baba.callvault.system.storage

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RepairSupersededEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #157: the storage review lists what retention leaves alone, and "these are mine" adopts only what the user ticked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnprovenReviewTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    @org.junit.Before
    fun clean_up_is_on() {
        // The storage line's count is written only while retention or the cap is on, as the sweep writes it.
        AppPreferences(context).setRetentionLocalDays(30)
    }

    @org.junit.After
    fun clean_up_off() {
        AppPreferences(context).setRetentionLocalDays(0)
    }

    private val builtIn = "20240101_101010.000+0200_in_0501111111.ogg"

    private fun row(name: String, origin: RecordingOrigin, size: Long = 100L) =
        RecordingEntry(name, localUri = "content://x/$name", localSizeBytes = size, lastModified = 5L, origin = origin)

    @Test
    fun `the list is exactly what the sweep would leave alone, an import and an own recording excluded`() {
        val rows = listOf(
            row("a.ogg", RecordingOrigin.FOUND), row("b.ogg", RecordingOrigin.DRIVE_SEEN), row("Recording_20240305_142210.m4a", RecordingOrigin.LEGACY),
            row(builtIn, RecordingOrigin.LEGACY), row("merged.m4a", RecordingOrigin.FOUND), row("c.ogg", RecordingOrigin.RECORDED),
            row("20260804_101010.123+0300_import_Standup.m4a", RecordingOrigin.FOUND),
        )

        val names = UnprovenReview.unprovenOf(rows, mergedNames = setOf("merged.m4a"), excluded = emptySet()).map { it.displayName }

        assertEquals(setOf("a.ogg", "b.ogg", "Recording_20240305_142210.m4a"), names.toSet())
    }

    @Test
    fun `confirming marks only the ticked rows that are still unproven`(): Unit = runBlocking {
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND))
        dao.upsert(row("b.ogg", RecordingOrigin.LEGACY))
        dao.upsert(row("own.ogg", RecordingOrigin.RECORDED))
        dao.upsert(row("pending.ogg", RecordingOrigin.UNKNOWN))
        dao.upsert(row("untouched.ogg", RecordingOrigin.FOUND))

        val changed = UnprovenReview.confirm(context, listOf("a.ogg", "b.ogg", "own.ogg", "pending.ogg", "gone.ogg").map(::item))

        assertEquals(2, changed)
        assertEquals(RecordingOrigin.CONFIRMED, dao.findByName("a.ogg")!!.origin)
        assertEquals(RecordingOrigin.CONFIRMED, dao.findByName("b.ogg")!!.origin)
        assertEquals("an own writer's row is not rewritten", RecordingOrigin.RECORDED, dao.findByName("own.ogg")!!.origin)
        assertEquals("the drain's UNKNOWN row is not rewritten", RecordingOrigin.UNKNOWN, dao.findByName("pending.ogg")!!.origin)
        assertEquals("nothing the user did not tick is adopted", RecordingOrigin.FOUND, dao.findByName("untouched.ogg")!!.origin)
    }

    @Test
    fun `a confirmed file is then swept like an own recording, and a long list is written in chunks`(): Unit = runBlocking {
        val names = (1..(UnprovenReview.CHUNK * 2 + 5)).map { "f$it.ogg" }
        names.forEach { dao.upsert(row(it, RecordingOrigin.FOUND)) }

        assertEquals(names.size, UnprovenReview.confirm(context, names.map(::item)))

        assertTrue(dao.getAll().all { RetentionPolicy.isOursToSweep(it, emptySet()) })
        assertTrue(UnprovenReview.list(context)!!.isEmpty())
    }

    private fun item(name: String) = UnprovenReview.Item(name, 100L, 5L, localUri = "content://x/$name", driveUri = null, localSize = 100L)

    @Test
    fun `confirming recounts from the catalogue, so only rows that really changed leave the count (L4)`(): Unit = runBlocking {
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND, 100L))
        dao.upsert(row("b.ogg", RecordingOrigin.FOUND, 300L))
        UnprovenKept.record(context, 9, 9_999L) // a stale figure, as an old sweep wrote it

        // "gone.ogg" is not a row: nothing of its size may be subtracted.
        UnprovenReview.confirm(context, listOf(item("a.ogg"), UnprovenReview.Item("gone.ogg", 5_000L, 5L, localUri = "content://x/gone.ogg", localSize = 5_000L)))

        assertEquals(UnprovenKept.Counts(1, 300L), UnprovenKept.read(context))
    }

    @Test
    fun `a file that replaced the listed one at the same URI, with another size or date, is not adopted (L2)`(): Unit = runBlocking {
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND, 100L))
        dao.upsert(row("b.ogg", RecordingOrigin.FOUND, 100L))
        val listed = UnprovenReview.list(context)!!
        // SAF document ids are path-based: the same URI can be a different file. One has another size, the other another date.
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND, 999L))
        dao.upsert(row("b.ogg", RecordingOrigin.FOUND, 100L).copy(lastModified = 77L))

        assertEquals(0, UnprovenReview.confirm(context, listed))

        assertEquals(RecordingOrigin.FOUND, dao.findByName("a.ogg")!!.origin)
        assertEquals(RecordingOrigin.FOUND, dao.findByName("b.ogg")!!.origin)
    }

    @Test
    fun `the review list carries the row's document, and what the user ticked is matched on it`(): Unit = runBlocking {
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND))

        val listed = UnprovenReview.list(context)!!

        assertEquals("content://x/a.ogg", listed.single().localUri)
        assertEquals(1, UnprovenReview.confirm(context, listed))
    }

    @Test
    fun `a sweep that recounts after a confirmation cannot put the old, larger count back (L4)`(): Unit = runBlocking {
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND, 100L))
        dao.upsert(row("b.ogg", RecordingOrigin.FOUND, 300L))
        UnprovenReview.confirm(context, UnprovenReview.list(context)!!.filter { it.displayName == "a.ogg" })

        UnprovenReview.recordCurrent(context) // the sweep's closing step, reading the catalogue afresh

        assertEquals(UnprovenKept.Counts(1, 300L), UnprovenKept.read(context))
    }

    @Test
    fun `the storage line's count is the review list's count, and unproven kinds the list does not show are not in it (L5)`(): Unit = runBlocking {
        dao.upsert(row("found.ogg", RecordingOrigin.FOUND, 100L))
        dao.upsert(row("seen.ogg", RecordingOrigin.DRIVE_SEEN, 200L).copy(localUri = null, localSizeBytes = null, driveUri = "content://d/seen", driveSizeBytes = 9_000L))
        dao.upsert(row("Recording_20240305_142210.m4a", RecordingOrigin.LEGACY, 400L))
        dao.upsert(row("pending.ogg", RecordingOrigin.UNKNOWN, 1_000L))
        dao.upsert(row("20260804_101010.123+0300_import_Standup.m4a", RecordingOrigin.IMPORTED, 2_000L))
        dao.upsert(row("own.ogg", RecordingOrigin.RECORDED, 4_000L))

        UnprovenReview.recordCurrent(context)

        val listed = UnprovenReview.list(context)!!
        assertEquals(setOf("found.ogg", "seen.ogg", "Recording_20240305_142210.m4a"), listed.map { it.displayName }.toSet())
        // Phone bytes only: the Drive-only row adds none, whatever size Drive listed.
        assertEquals(UnprovenKept.Counts(listed.size, 500L), UnprovenKept.read(context))
    }

    @Test
    fun `only FOUND, DRIVE_SEEN and unproven LEGACY rows are reviewable`() {
        fun reviewable(name: String, origin: RecordingOrigin) = UnprovenReview.isReviewable(row(name, origin), emptySet())
        assertTrue(reviewable("a.ogg", RecordingOrigin.FOUND))
        assertTrue(reviewable("a.ogg", RecordingOrigin.DRIVE_SEEN))
        assertTrue(reviewable("a.ogg", RecordingOrigin.LEGACY))
        assertEquals(false, reviewable(builtIn, RecordingOrigin.LEGACY))
        assertEquals(false, reviewable("a.ogg", RecordingOrigin.UNKNOWN))
        assertEquals(false, reviewable("20260804_101010.123+0300_import_Standup.m4a", RecordingOrigin.IMPORTED))
        assertEquals(false, reviewable("a.ogg", RecordingOrigin.RECORDED))
    }

    @Test
    fun `the list leaves out trashed and superseded rows, as the sweep does (L1)`(): Unit = runBlocking {
        dao.upsert(row("kept.ogg", RecordingOrigin.FOUND))
        dao.upsert(row("trashed.ogg", RecordingOrigin.FOUND))
        dao.upsert(row("original.ogg", RecordingOrigin.FOUND))
        RecordingDatabase.get(context).repairDao().upsertSuperseded(RepairSupersededEntry("original.ogg", null, null, null, null, "fixed.ogg", "id", at = 1L))
        TranscriptDatabase.get(context).trashDao().put(trashEntry("trashed.ogg"))

        assertEquals(listOf("kept.ogg"), UnprovenReview.list(context)!!.map { it.displayName })
        UnprovenReview.recordCurrent(context)
        assertEquals(1, UnprovenKept.read(context)!!.files)
    }

    private fun trashEntry(name: String) = com.baba.callvault.data.transcripts.db.TrashEntry(
        displayName = name, kind = com.baba.callvault.data.transcripts.db.TrashKind.RECORDING, state = com.baba.callvault.data.transcripts.db.TrashState.IN_TRASH,
        hidesName = true, trashedAt = 1L, keepDays = 30, localPlacement = com.baba.callvault.data.transcripts.db.LocalPlacement.MARKED,
        origLocalUri = "content://x/$name", localParentUri = null, trashLocalUri = null, localSize = 100L, localModified = 1L, driveUri = null,
        driveSize = null, driveModified = null, sidecarUris = "", catalogJson = null, label = null, appKey = null, durationMs = null, bytes = 100L, lastTryAt = 0L,
    )

    @Test
    fun `with retention and the cap both off the count written is zero, as the sweep writes it (L1)`(): Unit = runBlocking {
        val prefs = AppPreferences(context)
        prefs.setRetentionLocalDays(0); prefs.setRetentionDriveDays(0); prefs.setStorageCapBytes(0L)
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND))
        dao.upsert(row("b.ogg", RecordingOrigin.FOUND))

        UnprovenReview.confirm(context, UnprovenReview.list(context)!!.filter { it.displayName == "a.ogg" })

        assertEquals(UnprovenKept.Counts(0, 0L), UnprovenKept.read(context))
    }

    @Test
    fun `a confirmation that committed is reported as done even when the log line or the recount fails (9)`(): Unit = runBlocking {
        dao.upsert(row("a.ogg", RecordingOrigin.FOUND))
        val listed = UnprovenReview.list(context)!!
        io.mockk.mockkObject(RescueLog)
        io.mockk.every { RescueLog.usb(any(), any()) } throws IllegalStateException("log failed")
        try {
            assertEquals(1, UnprovenReview.confirm(context, listed))
        } finally {
            io.mockk.unmockkObject(RescueLog)
        }
        assertEquals(RecordingOrigin.CONFIRMED, dao.findByName("a.ogg")!!.origin)
    }
}
