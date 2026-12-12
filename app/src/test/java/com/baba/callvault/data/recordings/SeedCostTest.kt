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
import android.os.Bundle
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.CatalogMetaEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.storage.DriveCopier
import com.baba.callvault.system.storage.DriveCopyClient
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16-B round 2, M1 (BabApps #446): what a seed run costs.
 * - Only the names a run newly inserted go on the sidecar queue (an existing row's name is never re-flagged).
 * - The sidecar check lists each folder once per run, through the copier, never in the app process; a resume over an
 *   already-seeded catalog lists nothing for it.
 * - A list load restarts a STARTED seed only when its last run started over 1 h ago (`seed_attempted_at` in catalog_meta).
 * - A run that gave up waits for a folder change or a pull-to-refresh; `seeding` is false then, and it is read back from
 *   catalog_meta after a cold start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeedCostTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = RecordingDatabase.get(context)
    private val dao get() = db.recordingDao()
    private val device = "content://listfolder.test/tree/root".toUri()
    private var copierLists = 0
    private val hour = 3_600_000L

    private fun name(i: Int) = "20260101_10%04d.000+0200_in_0501111111.ogg".format(i)

    /** The `:drive` copier's MSG_LIST over the same fake provider, counted. */
    private val copier: () -> DriveCopier = {
        object : DriveCopier {
            override val where = "fake copier"
            override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome {
                copierLists++
                val names = ListFolderEquivalenceTest.Provider.rows.map { it.name }
                return DriveCopyClient.Outcome.Reply(
                    DriveCopyProtocol.listReply(DriveCopyProtocol.Listing(names, names.map { Uri.parse("$device/document/$it") }, names.map { 100L })),
                )
            }
            override fun close() = Unit
        }
    }

    private fun run() = CatalogSeedRun(context, plan = { RecordingsRepository.seedPlan(context) }, inCall = { false }, openCopier = copier)

    @Before
    fun setUp(): Unit = runBlocking {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        Robolectric.setupContentProvider(ListFolderEquivalenceTest.Provider::class.java, "listfolder.test")
        ListFolderEquivalenceTest.Provider.queries = 0
        ListFolderEquivalenceTest.Provider.nullCursor = false
        ListFolderEquivalenceTest.Provider.throwOnList = false
        ListFolderEquivalenceTest.Provider.rows = (1..3).map { ListFolderEquivalenceTest.Row(name(it), "audio/ogg", 100L, 5L) }
        AppPreferences(context).setStorageTarget(StorageTarget.LOCAL)
        AppPreferences(context).setRecordingFolderUri(device)
        AppPreferences(context).setDriveFolderUri(null)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        listOf(CatalogSeed.KEY, CatalogSeed.KEY_ATTEMPTED, CatalogSeed.KEY_GAVE_UP, CatalogSeed.KEY_TRIES).forEach { db.catalogMetaDao().delete(it) }
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "STARTED", 1L))
        val tdb = TranscriptDatabase.get(context)
        tdb.userSyncDao().reconcilePending(10_000).chunked(500).forEach { tdb.userSyncDao().clearReconcile(it) }
    }

    /** Leaves the shared catalog as it found it: empty rows, no seed keys (the gate's RecordingNoteTest ran after this in one JVM). */
    @After
    fun tearDown(): Unit = runBlocking {
        AppPreferences(context).setRecordingFolderUri(null)
        AppPreferences(context).setStorageTarget(StorageTarget.LOCAL)
        AppPreferences(context).setDriveFolderUri(null)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        listOf(CatalogSeed.KEY, CatalogSeed.KEY_ATTEMPTED, CatalogSeed.KEY_GAVE_UP, CatalogSeed.KEY_TRIES).forEach { db.catalogMetaDao().delete(it) }
        CatalogSeed.resetForTest()
    }

    @Test
    fun `only newly inserted names are queued, and a resume over a seeded catalog lists nothing for the sidecar check`() = runBlocking {
        dao.upsert(RecordingEntry(name(1), localUri = "content://kept/1", lastModified = 1L, origin = RecordingOrigin.RECORDED))
        val tdb = TranscriptDatabase.get(context)
        tdb.userSyncDao().clearReconcile(listOf(name(1)))
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "STARTED", 1L))

        assertEquals(CatalogSeedRun.Outcome.DONE, run().run(attempt = 0))
        assertEquals("the sidecar check listed the one folder once, in the copier", 1, copierLists)
        assertEquals("the app process listed the folder once, for the plan only", 1, ListFolderEquivalenceTest.Provider.queries)
        assertFalse("an existing row is never re-flagged", name(1) in tdb.userSyncDao().reconcilePending(10_000))

        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "STARTED", 2L))
        copierLists = 0
        run().run(attempt = 0)
        assertEquals("nothing new inserted: no sidecar listing at all", 0, copierLists)
    }

    @Test
    fun `a list load restarts a STARTED seed only when its last run started over an hour ago`() = runBlocking {
        val now = 10 * hour
        var enqueued = 0
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY_ATTEMPTED, (now - 30 * 60_000L).toString(), 1L))
        CatalogSeed.decide(db, folderKey = "k", now = now) { enqueued++ }
        assertEquals(0, enqueued)
        assertTrue("still seeding while it waits", CatalogSeed.seeding.value)

        CatalogSeed.decide(db, folderKey = "k", now = now + 31 * 60_000L) { enqueued++ }
        assertEquals(1, enqueued)
    }

    @Test
    fun `a seed that gave up waits for a folder change or a pull, and is not shown as seeding`() = runBlocking {
        var enqueued = 0
        CatalogSeed.markGaveUp(db, folderKey = "k", now = 98 * hour)
        assertFalse(CatalogSeed.seeding.value)

        CatalogSeed.decide(db, folderKey = "k", now = 99 * hour) { enqueued++ }
        assertEquals("same folders: no new episode", 0, enqueued)
        assertFalse(CatalogSeed.seeding.value)

        CatalogSeed.decide(db, folderKey = "another folder", now = 99 * hour) { enqueued++ }
        assertEquals("a folder change starts again", 1, enqueued)

        CatalogSeed.markGaveUp(db, folderKey = "k", now = 98 * hour)
        CatalogSeed.onPull(db) { enqueued++ }
        assertEquals("a pull starts again", 2, enqueued)
        CatalogSeed.decide(db, folderKey = "k", now = 99 * hour) { enqueued++ }
        assertEquals("and the give-up is forgotten", 3, enqueued)
    }

    // ---- Round 3, R2-M1: offline is not a failure, and a give-up is never permanent ----------------------------------------

    @Test
    fun `ten runs with no validated network count no tries, and the seed finishes when the network returns`() = runBlocking {
        val offline = SeedPlan(listOf(RecordingEntry(name(1), localUri = "$device/document/${name(1)}", lastModified = 1L, origin = RecordingOrigin.RECORDED)), listOf(SeedPlan.DRIVE_OFFLINE))
        repeat(10) { i ->
            val out = CatalogSeedRun(context, plan = { offline }, inCall = { false }, openCopier = copier, check = {}).run(attempt = i)
            assertEquals("run $i waits for the network", CatalogSeedRun.Outcome.RETRY, out)
        }
        assertEquals(0, CatalogSeed.triesOf(db))
        assertEquals(CatalogSeed.State.STARTED, CatalogSeed.stateOf(db))

        val online = CatalogSeedRun(context, plan = { SeedPlan(offline.rows, emptyList()) }, inCall = { false }, openCopier = copier, check = {}).run(attempt = 10)

        assertEquals(CatalogSeedRun.Outcome.DONE, online)
    }

    @Test
    fun `the seed worker waits for a connection whenever a Drive folder is in the setting`() {
        assertEquals(androidx.work.NetworkType.NOT_REQUIRED, CatalogSeedWorker.constraintsFor(context).requiredNetworkType)
        AppPreferences(context).setStorageTarget(StorageTarget.BOTH)
        AppPreferences(context).setDriveFolderUri("content://drive.test/tree/root".toUri())

        assertEquals(androidx.work.NetworkType.CONNECTED, CatalogSeedWorker.constraintsFor(context).requiredNetworkType)
    }

    @Test
    fun `the seed worker needs no connection for a device-only target even when a Drive folder is set`() {
        AppPreferences(context).setStorageTarget(StorageTarget.LOCAL)
        AppPreferences(context).setDriveFolderUri("content://drive.test/tree/root".toUri())

        assertEquals(androidx.work.NetworkType.NOT_REQUIRED, CatalogSeedWorker.constraintsFor(context).requiredNetworkType)
    }

    @Test
    fun `a give-up older than 24 h lets a list load restart the seed`() = runBlocking {
        var enqueued = 0
        CatalogSeed.markGaveUp(db, folderKey = "k", now = 1 * hour)
        CatalogSeed.decide(db, folderKey = "k", now = 24 * hour) { enqueued++ }
        assertEquals("under a day: still waiting", 0, enqueued)

        CatalogSeed.decide(db, folderKey = "k", now = 25 * hour + 1) { enqueued++ }

        assertEquals(1, enqueued)
        assertEquals("a new episode gets its five tries again", 0, CatalogSeed.triesOf(db))
    }

    @Test
    fun `after a cold start the seeding flag is read back from catalog_meta`() = runBlocking {
        CatalogSeed.resetForTest()
        assertFalse(CatalogSeed.seeding.value)

        CatalogSeed.restore(db, folderKey = "k")

        assertTrue(CatalogSeed.seeding.value)
    }
}
