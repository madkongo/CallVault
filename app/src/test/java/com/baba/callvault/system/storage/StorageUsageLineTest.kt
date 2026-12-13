/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.LocalUsageRow
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §5.1 (#376), T10 and the move-progress line (r3, L3): what the library uses, with unknown sizes stated, the waiting bytes,
 * the free space of the folder's volume, and a hidden row (plus its always-on line) when the catalog cannot be read. The aggregate
 * runs against the real recordings.db.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StorageUsageLineTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
    private val gb = 3_200_000_000L

    @After
    fun resetPrefs() {
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setRecordingFolderUri(null)
    }

    private fun usage(
        calls: Int = 412, known: Long = gb, unmeasured: Int = 0, waiting: Long = 0L,
        free: StorageUsage.Free = StorageUsage.Free.Phone(12_000_000_000L), move: Int? = null, unproven: UnprovenKept.Counts? = null,
        spaceLimitSet: Boolean = false,
    ) = StorageUsage(calls, known, unmeasured, waiting, free, move, unproven, spaceLimitSet)

    @Test
    fun `all sizes known says about, with the call count and the free space`() {
        assertEquals(
            listOf(
                "Recordings use about ${size(gb)} on this phone (412 calls).",
                "Free on this phone: ${size(12_000_000_000L)}",
            ),
            StorageUsageText.lines(context, usage()),
        )
    }

    @Test
    fun `some sizes unknown says at least, and how many are not measured yet`() {
        assertEquals(
            "Recordings use at least ${size(gb)} on this phone (412 calls, 12 not measured yet).",
            StorageUsageText.lines(context, usage(unmeasured = 12)).first(),
        )
    }

    @Test
    fun `waiting bytes add their own line, and none when nothing waits`() {
        val lines = StorageUsageText.lines(context, usage(waiting = 40_000_000L))
        assertTrue(lines.toString(), "Plus ${size(40_000_000L)} waiting in CallVault." in lines)
        assertTrue(StorageUsageText.lines(context, usage()).none { it.startsWith("Plus") })
    }

    @Test
    fun `free space names the folder's volume, and an unresolved volume says unknown`() {
        assertEquals("Free space: unknown", StorageUsageText.lines(context, usage(free = StorageUsage.Free.Unknown)).last())
        assertEquals(
            "Free where recordings are saved: ${size(5_000_000_000L)}",
            StorageUsageText.lines(context, usage(free = StorageUsage.Free.OtherVolume(5_000_000_000L))).last(),
        )
    }

    @Test
    fun `a folder on another volume is not called this phone (round 2, L5)`() {
        val lines = StorageUsageText.lines(context, usage(free = StorageUsage.Free.OtherVolume(5_000_000_000L)))
        assertEquals("Recordings use about ${size(gb)} in the recording folder (412 calls).", lines.first())
        assertEquals(
            "Recordings use at least ${size(gb)} in the recording folder (412 calls, 12 not measured yet).",
            StorageUsageText.lines(context, usage(unmeasured = 12, free = StorageUsage.Free.OtherVolume(1L))).first(),
        )
    }

    @Test
    fun `move progress shows only with candidates`() {
        assertTrue(
            "3 calls are still on this phone while CallVault checks their Drive copies." in StorageUsageText.lines(context, usage(move = 3)),
        )
        assertTrue(
            "1 call is still on this phone while CallVault checks its Drive copy." in StorageUsageText.lines(context, usage(move = 1)),
        )
        assertTrue(StorageUsageText.lines(context, usage(move = 0)).none { "still on this phone" in it })
        assertTrue(StorageUsageText.lines(context, usage(move = null)).none { "still on this phone" in it })
    }

    @Test
    fun `files retention leaves alone for want of proof are told with their size and what to do, and not when there are none (BabApps #157)`() {
        val lines = StorageUsageText.lines(context, usage(unproven = UnprovenKept.Counts(3, 40_000_000L)))
        val expected = "3 files in your recording folders are kept because CallVault can't prove it made them. Automatic deletion leaves them alone. " +
            "You can delete them yourself in the recordings list."
        assertTrue(lines.toString(), expected in lines)
        assertTrue(lines.toString(), "${size(40_000_000L)} of that is on this phone." in lines)
        assertTrue("no space-limit clause while no limit is set", lines.none { "space limit" in it })
        assertTrue(StorageUsageText.lines(context, usage(unproven = UnprovenKept.Counts(1, 5L))).any { it.startsWith("1 file in") })
        assertTrue("no review action is offered (it moved to #594)", lines.none { "Review" in it || "review" in it })
        assertTrue("no size line when nothing is on the phone (L6)", StorageUsageText.lines(context, usage(unproven = UnprovenKept.Counts(2, 0L))).none { "of that" in it || "(0" in it })
        assertTrue(StorageUsageText.lines(context, usage(unproven = UnprovenKept.Counts(0, 0L))).none { "leave" in it })
        assertTrue(StorageUsageText.lines(context, usage(unproven = null)).none { "leave" in it })
    }

    @Test
    fun `the space-limit clause is shown only when a space limit is set, and only with files left alone`() {
        val withLimit = StorageUsageText.lines(context, usage(unproven = UnprovenKept.Counts(3, 40_000_000L), spaceLimitSet = true))
        assertTrue(withLimit.toString(), "Files like these don't count toward the space limit." in withLimit)
        assertTrue(StorageUsageText.lines(context, usage(unproven = UnprovenKept.Counts(3, 0L), spaceLimitSet = true)).any { "space limit" in it })
        assertTrue(StorageUsageText.lines(context, usage(unproven = null, spaceLimitSet = true)).none { "space limit" in it })
        assertTrue(StorageUsageText.lines(context, usage(unproven = UnprovenKept.Counts(3, 40_000_000L), spaceLimitSet = false)).none { "space limit" in it })
    }

    @Test
    fun `the reader says whether a space limit is set`(): Unit = runBlocking {
        val dao = RecordingDatabase.get(context).recordingDao()
        suspend fun read() = StorageUsageReader.read(context, localUsage = { dao.localUsage() }, waitingBytes = { 0L }, free = { StorageUsage.Free.Unknown }, movePending = { null }, log = {})!!
        prefs.setStorageCapBytes(0L)
        assertEquals(false, read().spaceLimitSet)
        prefs.setStorageCapBytes(5_000_000_000L)
        try {
            assertEquals(true, read().spaceLimitSet)
        } finally {
            prefs.setStorageCapBytes(0L)
        }
    }

    @Test
    fun `the unproven count round-trips, and the reader hides it while retention and the cap are both off`(): Unit = runBlocking {
        assertNull(UnprovenKept.read(context))
        UnprovenKept.record(context, 5, 1234L)
        assertEquals(UnprovenKept.Counts(5, 1234L), UnprovenKept.read(context))
        val dao = RecordingDatabase.get(context).recordingDao()
        suspend fun read() = StorageUsageReader.read(context, localUsage = { dao.localUsage() }, waitingBytes = { 0L }, free = { StorageUsage.Free.Unknown }, movePending = { null }, log = {})!!
        prefs.setRetentionLocalDays(0); prefs.setRetentionDriveDays(0); prefs.setStorageCapBytes(0L)
        assertNull("both off: nothing is being kept alone", read().unprovenKept)
        prefs.setRetentionLocalDays(7)
        assertEquals(UnprovenKept.Counts(5, 1234L), read().unprovenKept)
        prefs.setRetentionLocalDays(0)
    }

    @Test
    fun `a count that cannot be read is told in the always-on log, not dropped silently (BabApps #157, LOW-2)`(): Unit = runBlocking {
        val told = mutableListOf<String>()
        io.mockk.mockkObject(com.baba.callvault.system.diagnostics.CallEndLog)
        io.mockk.every { com.baba.callvault.system.diagnostics.CallEndLog.record(any(), any()) } answers { told += secondArg<com.baba.callvault.utils.safelog.SafeLine>().render() }
        io.mockk.mockkObject(RecordingDatabase.Companion)
        io.mockk.every { RecordingDatabase.get(any()) } throws IllegalStateException("database is locked")
        try {
            assertNull(UnprovenKept.read(context))
        } finally {
            io.mockk.unmockkAll()
        }
        assertEquals(1, told.size)
        assertTrue(told.toString(), told.single().startsWith("retention: the count of files left alone could not be read"))
    }

    @Test
    fun `a count that was never written is not an error and tells nothing`(): Unit = runBlocking {
        val told = mutableListOf<String>()
        io.mockk.mockkObject(com.baba.callvault.system.diagnostics.CallEndLog)
        io.mockk.every { com.baba.callvault.system.diagnostics.CallEndLog.record(any(), any()) } answers { told += secondArg<com.baba.callvault.utils.safelog.SafeLine>().render() }
        try {
            assertNull(UnprovenKept.read(context))
        } finally {
            io.mockk.unmockkAll()
        }
        assertEquals(emptyList<String>(), told)
    }

    @Test
    fun `the aggregate counts device copies only, with unmeasured sizes apart`(): Unit = runBlocking {
        val dao = RecordingDatabase.get(context).recordingDao()
        dao.upsert(RecordingEntry("20260101_100000.000+0200_in_5550001.ogg", localUri = "content://x/1", localSizeBytes = 100L, origin = RecordingOrigin.RECORDED))
        dao.upsert(RecordingEntry("20260101_110000.000+0200_in_5550002.ogg", localUri = "content://x/2", localSizeBytes = 250L, origin = RecordingOrigin.RECORDED))
        dao.upsert(RecordingEntry("20260101_120000.000+0200_in_5550003.ogg", localUri = "content://x/3", localSizeBytes = null, origin = RecordingOrigin.RECORDED))
        dao.upsert(RecordingEntry("20260101_130000.000+0200_in_5550004.ogg", driveUri = "content://d/4", driveSizeBytes = 999L, origin = RecordingOrigin.RECORDED))

        val usage = StorageUsageReader.read(
            context, localUsage = { dao.localUsage() }, waitingBytes = { 7L }, free = { StorageUsage.Free.Unknown }, movePending = { null }, log = {},
        )!!

        assertEquals(3, usage.calls)
        assertEquals(350L, usage.knownBytes)
        assertEquals(1, usage.unmeasured)
        assertEquals(7L, usage.waitingBytes)
    }

    @Test
    fun `an empty catalog is zero calls, not unknown`(): Unit = runBlocking {
        val dao = RecordingDatabase.get(context).recordingDao()
        val usage = StorageUsageReader.read(context, localUsage = { dao.localUsage() }, waitingBytes = { 0L }, free = { StorageUsage.Free.Unknown }, movePending = { null }, log = {})!!
        assertEquals(0, usage.calls)
        assertEquals(0L, usage.knownBytes)
        assertEquals(0, usage.unmeasured)
    }

    @Test
    fun `an unreadable catalog hides the row and says so in the always-on log`(): Unit = runBlocking {
        val lines = mutableListOf<String>()
        val usage = StorageUsageReader.read(
            context, localUsage = { error("database is locked") }, waitingBytes = { 0L }, free = { StorageUsage.Free.Unknown },
            movePending = { null }, log = { lines += it.render() },
        )
        assertNull(usage)
        assertEquals(listOf("storage usage: catalog unreadable"), lines)
    }

    @Test
    fun `the move count is read back in DRIVE mode only`(): Unit = runBlocking {
        MovePending.record(context, 4)
        prefs.setStorageTarget(StorageTarget.DRIVE)
        assertEquals(4, MovePending.readForDriveMode(context))
        prefs.setStorageTarget(StorageTarget.BOTH)
        assertNull(MovePending.readForDriveMode(context))
    }

    @Test
    fun `the folder's volume is resolved from the tree, and any other provider is not guessed`() {
        assertEquals("primary", RecordingVolume.volumeIdOf(Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ARecordings")))
        assertEquals("1234-ABCD", RecordingVolume.volumeIdOf(Uri.parse("content://com.android.externalstorage.documents/tree/1234-ABCD%3ACalls")))
        assertNull(RecordingVolume.volumeIdOf(Uri.parse("content://com.google.android.apps.docs.storage/tree/abc")))
        assertNull(RecordingVolume.volumeIdOf(null))

        prefs.setRecordingFolderUri(null)
        assertTrue(RecordingVolume.free(context) is StorageUsage.Free.Phone)
        prefs.setRecordingFolderUri(Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ARecordings"))
        assertTrue(RecordingVolume.free(context) is StorageUsage.Free.Phone)
        prefs.setRecordingFolderUri(Uri.parse("content://com.google.android.apps.docs.storage/tree/abc"))
        assertEquals(StorageUsage.Free.Unknown, RecordingVolume.free(context))
        prefs.setRecordingFolderUri(Uri.parse("content://com.android.externalstorage.documents/tree/9999-0000%3ACalls"))
        assertEquals("a volume that is not mounted is unknown", StorageUsage.Free.Unknown, RecordingVolume.free(context))
    }

    @Test
    fun `the line sits above Limit space used, and both move-proof workers write the count`() {
        val rows = G16dSource.body("ui/screens/SettingsStorageSection.kt", "internal fun RetentionPolicyRows(")
        val line = rows.indexOf("StorageUsageLine(")
        assertTrue(rows, line >= 0)
        assertTrue("above the cap row", line < rows.indexOf("R.string.storage_cap_label"))
        assertTrue(G16dSource.text("system/storage/SyncSweepWorker.kt").contains("MovePending.record("))
        assertTrue(G16dSource.text("system/storage/DriveCatchUpWorker.kt").contains("MovePending.record("))
    }
}
