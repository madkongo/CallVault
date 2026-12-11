/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.CatalogMetaEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §3.3 (#386, H3, BabApps #446), `CatalogSeedWorkerTest`: the seed runs in a resumable worker, not on the list path. Table T9
 * (the decision from `catalog_meta.seed_state`, a missing row being NONE whatever the count); insert-ignore; the user-data reconcile
 * per batch of 200; a call between batches → retry; a folder part that cannot be read keeps STARTED and retries, capped at 5 tries,
 * with the other folder's rows kept. (The `origin` clause of the design's row is G16-C's.)
 *
 * | Catalog count | seed_state | Decision |
 * |---|---|---|
 * | 0 | NONE (missing row) | write STARTED, enqueue; Home shows "Finding your recordings…" |
 * | > 0 | NONE (missing row) | seed (insert-ignore keeps the rows) |
 * | any | STARTED | resume (KEEP) |
 * | > 0 | DONE | nothing |
 * | — | a folder's part is unknown | STARTED stays; retry; the other folder's rows are kept |
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CatalogSeedWorkerTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = RecordingDatabase.get(context)
    private val dao get() = db.recordingDao()
    private val reconciled = ArrayList<List<String>>()
    private var calls = 0
    private val device = "content://seed.test/tree/dev".toUri()
    private val drive = "content://seed.test/tree/drive".toUri()

    private fun name(i: Int) = "20260101_10%04d.000+0200_in_0501111111.ogg".format(i)
    private fun entry(i: Int) = RecordingEntry(name(i), localUri = "$device/document/${name(i)}", localSizeBytes = 10L, lastModified = i.toLong(), origin = RecordingOrigin.RECORDED)

    private fun run(plan: SeedPlan, inCallAfter: Int = Int.MAX_VALUE) = CatalogSeedRun(
        context,
        plan = { plan },
        inCall = { calls++ >= inCallAfter },
        check = { reconciled += it.toList() },
    )

    @Before
    fun setUp(): Unit = runBlocking {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        // The seed's keys: the state, and round 2's restart floor and give-up (a run in another test leaves its start stamp).
        listOf(CatalogSeed.KEY, CatalogSeed.KEY_ATTEMPTED, CatalogSeed.KEY_GAVE_UP, CatalogSeed.KEY_TRIES).forEach { db.catalogMetaDao().delete(it) }
    }

    /** Leaves the shared catalog empty and the seed keys gone, for whatever runs next in this JVM. */
    @After
    fun tearDown(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        listOf(CatalogSeed.KEY, CatalogSeed.KEY_ATTEMPTED, CatalogSeed.KEY_GAVE_UP, CatalogSeed.KEY_TRIES).forEach { db.catalogMetaDao().delete(it) }
        CatalogSeed.resetForTest()
        CatalogSeedWorker.planOverride = null
        CatalogSeedWorker.copierFactory = null
    }

    private var enqueued = 0

    @Test
    fun `T9 - an empty catalog with no seed state writes STARTED, enqueues, and Home is told it is seeding`() = runBlocking {
        assertEquals(CatalogSeed.Decision.SEED, CatalogSeed.decide(db) { enqueued++ })

        assertEquals(CatalogSeed.State.STARTED, CatalogSeed.stateOf(db))
        assertTrue(CatalogSeed.seeding.value)
        assertEquals(1, enqueued)
    }

    @Test
    fun `T9 - rows but no seed state still seeds, whatever the count`() = runBlocking {
        dao.upsert(entry(1))

        assertEquals(CatalogSeed.Decision.SEED, CatalogSeed.decide(db) { enqueued++ })
        assertEquals(CatalogSeed.State.STARTED, CatalogSeed.stateOf(db))
        assertEquals(1, enqueued)
    }

    @Test
    fun `T9 - STARTED resumes and DONE does nothing`() = runBlocking {
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "STARTED", 1L))
        assertEquals(CatalogSeed.Decision.RESUME, CatalogSeed.decide(db) { enqueued++ })
        assertTrue(CatalogSeed.seeding.value)
        assertEquals("a resume enqueues (KEEP keeps a running one)", 1, enqueued)

        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "DONE", 2L))
        dao.upsert(entry(1))
        assertEquals(CatalogSeed.Decision.NOTHING, CatalogSeed.decide(db) { enqueued++ })
        assertFalse(CatalogSeed.seeding.value)
        assertEquals(1, enqueued)
    }

    @Test
    fun `a value this build does not know reads as NONE and seeds`() = runBlocking {
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "SOMETHING_NEWER", 1L))
        assertEquals(CatalogSeed.Decision.SEED, CatalogSeed.decide(db) { enqueued++ })
    }

    @Test
    fun `a seed inserts in batches of 200, checks the sidecars once for what it inserted, keeps existing rows, and ends DONE`() = runBlocking {
        val existing = entry(3).copy(localUri = "content://kept/3", durationSeconds = 42L)
        dao.upsert(existing)
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "STARTED", 1L))

        val out = run(SeedPlan((0 until 450).map(::entry), emptyList())).run(attempt = 0)

        assertEquals(CatalogSeedRun.Outcome.DONE, out)
        assertEquals(450, dao.count())
        assertEquals("insert-ignore keeps the row that was there", existing, dao.findByName(name(3)))
        assertEquals("one sidecar check per run, for the 449 names this run inserted (round 2, M1)", listOf(449), reconciled.map { it.size })
        assertEquals(CatalogSeed.State.DONE, CatalogSeed.stateOf(db))
        assertFalse(CatalogSeed.seeding.value)
    }

    @Test
    fun `a call between batches ends the run for a retry, with the state still STARTED`() = runBlocking {
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "STARTED", 1L))

        val out = run(SeedPlan((0 until 450).map(::entry), emptyList()), inCallAfter = 0).run(attempt = 0)

        assertEquals(CatalogSeedRun.Outcome.CALL, out)
        assertEquals("the first batch went in before the call", 200, dao.count())
        assertEquals(CatalogSeed.State.STARTED, CatalogSeed.stateOf(db))
    }

    @Test
    fun `an unreadable Drive part keeps STARTED and retries, the device rows are kept, and the fifth try gives up until the next list load`() = runBlocking {
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "STARTED", 1L))
        val plan = SeedPlan((0 until 3).map(::entry), listOf("drive"))

        assertEquals(CatalogSeedRun.Outcome.RETRY, run(plan).run(attempt = 0))
        assertEquals(3, dao.count())
        assertEquals(CatalogSeed.State.STARTED, CatalogSeed.stateOf(db))
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY_TRIES, "4", 1L)) // four counted tries before this one (round 3)
        assertEquals(CatalogSeedRun.Outcome.GAVE_UP, run(plan).run(attempt = 4))
        assertEquals(CatalogSeed.State.STARTED, CatalogSeed.stateOf(db))
    }

    @Test
    fun `the worker maps the outcomes - retry while tries remain, success after the fifth`() = runBlocking {
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "STARTED", 1L))
        CatalogSeedWorker.planOverride = { SeedPlan(listOf(entry(1)), listOf("drive")) }
        CatalogSeedWorker.copierFactory = { FakePresenceCopier().apply { listDies = true }.factory()() }

        val first = TestListenableWorkerBuilder<CatalogSeedWorker>(context).setRunAttemptCount(0).build().doWork()
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY_TRIES, "4", 1L)) // the count is the seed's own, not runAttemptCount (round 3)
        val fifth = TestListenableWorkerBuilder<CatalogSeedWorker>(context).setRunAttemptCount(4).build().doWork()

        assertEquals(ListenableWorker.Result.retry(), first)
        assertEquals(ListenableWorker.Result.success(), fifth)
        assertEquals(CatalogSeed.State.STARTED, CatalogSeed.stateOf(db))
    }

    @Test
    fun `Both mode - a Drive copy annotates a device row that has none, and never replaces one`() = runBlocking {
        dao.upsert(entry(1))
        dao.upsert(entry(2).copy(driveUri = "content://drive/kept"))
        val plan = SeedPlan(
            listOf(entry(1).copy(driveUri = "$drive/document/${name(1)}", driveSizeBytes = 10L), entry(2).copy(driveUri = "$drive/document/other")),
            emptyList(),
        )

        run(plan).run(attempt = 0)

        assertEquals("$drive/document/${name(1)}", dao.findByName(name(1))!!.driveUri)
        assertEquals("content://drive/kept", dao.findByName(name(2))!!.driveUri)
    }

    @Test
    fun `the plan - each target's folders, a Drive part only on a validated network, and an unreadable folder is an unknown part`() {
        val listing = mapOf(
            device to listOf(item(name(1), device), item("20260916_101010.123+0300_import_voice-note.ogg", device)),
            drive to listOf(item(name(1), drive), item(name(2), drive)),
        )
        val list: (Uri) -> List<RecordingsRepository.RecordingItem>? = { listing[it] }

        val both = RecordingsRepository.seedPlan(StorageTarget.BOTH, device, drive, driveAllowed = true, list = list)
        assertEquals(setOf(name(1), "20260916_101010.123+0300_import_voice-note.ogg"), both.rows.map { it.displayName }.toSet())
        assertEquals("$drive/document/${name(1)}", both.rows.single { it.displayName == name(1) }.driveUri)
        assertTrue(both.unknownParts.isEmpty())

        val offline = RecordingsRepository.seedPlan(StorageTarget.BOTH, device, drive, driveAllowed = false, list = list)
        assertEquals("no validated network is its own, uncounted reason (round 3)", listOf(SeedPlan.DRIVE_OFFLINE), offline.unknownParts)
        assertNull(offline.rows.single { it.displayName == name(1) }.driveUri)

        val driveOnly = RecordingsRepository.seedPlan(StorageTarget.DRIVE, device, drive, driveAllowed = true, list = list)
        assertEquals(setOf(name(1), name(2), "20260916_101010.123+0300_import_voice-note.ogg"), driveOnly.rows.map { it.displayName }.toSet())
        assertNull("in Drive-only mode a call is taken from Drive, not the leftover device copy", driveOnly.rows.single { it.displayName == name(1) }.localUri)

        val local = RecordingsRepository.seedPlan(StorageTarget.LOCAL, device, drive, driveAllowed = false, list = list)
        assertTrue("no Drive part in Local mode", local.unknownParts.isEmpty())

        val unreadable = RecordingsRepository.seedPlan(StorageTarget.LOCAL, device, null, driveAllowed = true, list = { null })
        assertEquals(listOf("device"), unreadable.unknownParts)
    }

    private fun item(n: String, folder: Uri) = RecordingsRepository.RecordingItem(
        uri = "$folder/document/$n".toUri(), displayName = n, sizeBytes = 10L, lastModified = 1L,
        direction = null, displayDate = null, startedAtMillis = null, number = null,
    )
}
