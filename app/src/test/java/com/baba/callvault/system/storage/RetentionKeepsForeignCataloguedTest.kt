/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.UntrackedRecordings
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.coVerify
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A foreign file the rescan or the first-run seed catalogued must still never be deleted by retention or the size
 * cap (review C10, second pass): being in the catalog shows it in the list, it does not make it CallVault's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetentionKeepsForeignCataloguedTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val parts get() = RecordingDatabase.get(context).mergePartDao()
    private val old = 1_000L
    private val foreign = "audio_2024-03-05_14-22-10.ogg"
    private val ours = "20240101_101010.000+0200_in_0501111111.ogg"
    private val mergedForeignShape = "Recording_20240305_142210.m4a"

    private fun local(name: String) = "content://com.example.dev/tree/r/document/$name"

    @Before
    fun setUp(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        prefs.setRecordingFolderUri(null)
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setFileNameTemplate(AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE)
        prefs.setRetentionDriveDays(0)
        // The foreign file is in the catalogue (a rescan found it) with the FOUND origin: nobody proved CallVault wrote it.
        dao.upsert(RecordingEntry(foreign, localUri = local(foreign), localSizeBytes = 500L, lastModified = old, origin = RecordingOrigin.FOUND))
        listOf(ours, mergedForeignShape).forEachIndexed { i, n ->
            dao.upsert(RecordingEntry(n, localUri = local(n), localSizeBytes = 500L, lastModified = old + i + 1, origin = RecordingOrigin.RECORDED))
        }
        // A merge output is CallVault's whatever its name: the merge wrote it.
        parts.insertAll(listOf(MergePartEntry(mergedForeignShape, 1, "x.m4a", 0, 1, 0L, 1L, 1L, 0L, 0L)))
        mockkObject(RecordingsRepository)
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } returns true
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        parts.deleteParts(mergedForeignShape)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        prefs.setRetentionLocalDays(0)
        prefs.setStorageCapBytes(0L)
    }

    private fun sweep() = runBlocking {
        assertEquals(ListenableWorker.Result.success(), TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork())
    }

    private fun deleted(name: String) = runCatching {
        coVerify(atLeast = 1) { RecordingsRepository.deleteCopy(any(), Uri.parse(local(name)), any()) }
    }.isSuccess

    @Test
    fun `age retention never deletes a catalogued foreign file`() {
        prefs.setRetentionLocalDays(7)

        sweep()

        assertFalse(deleted(foreign))
        assertTrue(deleted(ours))
        assertTrue(deleted(mergedForeignShape))
    }

    @Test
    fun `the size cap never evicts a catalogued foreign file`() {
        prefs.setStorageCapBytes(100L)

        sweep()

        assertFalse(deleted(foreign))
        assertTrue(deleted(ours))
    }

    @Test
    fun `a custom template without a date never lets a found file be swept by age (157)`() {
        // `audio_{day-}_{time-}` compiles to a grammar that fits another app's `audio_2024-03-05_14-22-10`.
        prefs.setFileNameTemplate("audio_{day-}_{time-}")
        prefs.setRetentionLocalDays(7)

        sweep()

        assertFalse(deleted(foreign))
        assertTrue("its own recording still goes", deleted(ours))
    }

    @Test
    fun `unproven bytes never count toward the cap, so they cannot push own recordings out (157)`() {
        // 500 B unproven + 500 B own + 500 B merge output. The cap governs what CallVault manages: 1000 B is exactly the own bytes.
        prefs.setStorageCapBytes(1000L)

        sweep()

        assertFalse(deleted(foreign))
        assertFalse("its own recordings fit the cap without the stranger's bytes", deleted(ours))
        assertFalse(deleted(mergedForeignShape))
    }

    @Test
    fun `the cap still evicts own recordings when they alone exceed it (157)`() {
        prefs.setStorageCapBytes(500L)

        sweep()

        assertFalse(deleted(foreign))
        assertTrue("the oldest own recording goes", deleted(ours))
        assertFalse("and it stops the moment the own bytes fit", deleted(mergedForeignShape))
    }

    @Test
    fun `a found file with a built-in CallVault name is kept too, the origin decides (157)`() {
        val found = "20240102_101010.000+0200_in_0502222222.ogg"
        runBlocking { dao.upsert(RecordingEntry(found, localUri = local(found), localSizeBytes = 500L, lastModified = old, origin = RecordingOrigin.FOUND)) }
        prefs.setRetentionLocalDays(7)

        sweep()

        assertFalse(deleted(found))
    }

    @Test
    fun `a row from before the origin column goes only on the built-in stamp (157)`() {
        val legacyStamped = "20240103_101010.000+0200_in_0503333333.ogg"
        val legacyForeignShape = "audio_2024-03-06_14-22-10.ogg"
        runBlocking {
            dao.upsert(RecordingEntry(legacyStamped, localUri = local(legacyStamped), localSizeBytes = 500L, lastModified = old, origin = RecordingOrigin.LEGACY))
            dao.upsert(RecordingEntry(legacyForeignShape, localUri = local(legacyForeignShape), localSizeBytes = 500L, lastModified = old, origin = RecordingOrigin.LEGACY))
        }
        prefs.setFileNameTemplate("audio_{day-}_{time-}")
        prefs.setRetentionLocalDays(7)

        sweep()

        assertTrue(deleted(legacyStamped))
        assertFalse(deleted(legacyForeignShape))
    }

    @Test
    fun `a sweep that left a file alone for want of proof records how many and how big, for the storage line (157)`(): Unit = runBlocking {
        prefs.setRetentionLocalDays(7)

        sweep()

        assertEquals("the one found file", UnprovenKept.Counts(1, 500L), UnprovenKept.read(context))
    }

    @Test
    fun `a sweep with nothing unproven records zero, so the line goes away (157)`(): Unit = runBlocking {
        dao.deleteByName(foreign)
        UnprovenKept.record(context, 4, 99L)
        prefs.setRetentionLocalDays(7)

        sweep()

        assertEquals(UnprovenKept.Counts(0, 0L), UnprovenKept.read(context))
    }

    @Test
    fun `a sweep with retention and the cap both off records zero (157)`(): Unit = runBlocking {
        UnprovenKept.record(context, 4, 99L)

        sweep()

        assertEquals(UnprovenKept.Counts(0, 0L), UnprovenKept.read(context))
    }

    @Test
    fun `a rowless file seen in both folders is not in the count the storage line cannot show (157, L5)`(): Unit = runBlocking {
        fun item(n: String) = RecordingsRepository.RecordingItem(
            uri = Uri.parse("content://x/$n"), displayName = n, sizeBytes = 70L, lastModified = 1L, direction = null, displayDate = null, startedAtMillis = 1L, number = null,
        )
        mockkObject(UntrackedRecordings)
        // "stray.ogg" in the device and the Drive folder; `ours` already has a row (a copy in the other folder only).
        coEvery { UntrackedRecordings.find(any()) } returns UntrackedRecordings.Found(
            device = emptyList(), drive = emptyList(), leftAlone = listOf(item("stray.ogg"), item("stray.ogg"), item(ours)),
        )
        prefs.setRetentionLocalDays(7)

        sweep()

        assertEquals("only the found row; strays are not in the number (L5)", UnprovenKept.Counts(1, 500L), UnprovenKept.read(context))
    }

    private fun nightlyLines(block: () -> Unit): List<String> {
        val lines = mutableListOf<String>()
        mockkObject(com.baba.callvault.integrations.adb.UsbDebuggingEvents)
        every { com.baba.callvault.integrations.adb.UsbDebuggingEvents.record(any(), any(), any()) } answers { lines += secondArg<com.baba.callvault.utils.safelog.SafeLine>().render() }
        block()
        return lines.filter { it.startsWith("retention: left ") }
    }

    @Test
    fun `the nightly line is written when a catalogued file was left alone (157)`() {
        prefs.setRetentionLocalDays(7)

        val lines = nightlyLines { sweep() }

        assertEquals(lines.toString(), 1, lines.size)
    }

    @Test
    fun `the nightly line is written when only a rowless file was left alone (157)`() {
        runBlocking { dao.deleteByName(foreign) }
        mockkObject(UntrackedRecordings)
        val stray = RecordingsRepository.RecordingItem(
            uri = Uri.parse("content://x/stray.ogg"), displayName = "stray.ogg", sizeBytes = 70L, lastModified = 1L, direction = null, displayDate = null, startedAtMillis = 1L, number = null,
        )
        coEvery { UntrackedRecordings.find(any()) } returns UntrackedRecordings.Found(device = emptyList(), drive = emptyList(), leftAlone = listOf(stray))
        prefs.setRetentionLocalDays(7)

        val lines = nightlyLines { sweep() }

        assertEquals(lines.toString(), 1, lines.size)
    }

    @Test
    fun `a night with nothing left alone writes no nightly line but still resets a stale count (157)`(): Unit = runBlocking {
        dao.deleteByName(foreign)
        UnprovenKept.record(context, 4, 99L)
        prefs.setRetentionLocalDays(7)

        val lines = nightlyLines { sweep() }

        assertEquals(emptyList<String>(), lines)
        assertEquals(UnprovenKept.Counts(0, 0L), UnprovenKept.read(context))
    }

    @Test
    fun `a sweep asked to stop leaves the count as it was (157)`(): Unit = runBlocking {
        UnprovenKept.record(context, 9, 9L)
        prefs.setRetentionLocalDays(7)
        val worker = TestListenableWorkerBuilder<RetentionSweepWorker>(context).build()
        worker.stop(androidx.work.WorkInfo.STOP_REASON_UNKNOWN)

        worker.doWork()

        assertEquals(UnprovenKept.Counts(9, 9L), UnprovenKept.read(context))
    }
}
