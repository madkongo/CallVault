/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.CatalogMetaEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.storage.DriveCopier
import com.baba.callvault.system.storage.DriveCopyClient
import com.baba.callvault.system.storage.DriveCopyProtocol
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        Robolectric.setupContentProvider(ListFolderEquivalenceTest.Provider::class.java, "listfolder.test")
        ListFolderEquivalenceTest.Provider.queries = 0
        ListFolderEquivalenceTest.Provider.nullCursor = false
        ListFolderEquivalenceTest.Provider.throwOnList = false
        ListFolderEquivalenceTest.Provider.rows = (1..3).map { ListFolderEquivalenceTest.Row(name(it), "audio/ogg", 100L, 5L) }
        AppPreferences(context).setStorageTarget(StorageTarget.LOCAL)
        AppPreferences(context).setRecordingFolderUri(device)
        AppPreferences(context).setDriveFolderUri(null)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        listOf(CatalogSeed.KEY, CatalogSeed.KEY_ATTEMPTED, CatalogSeed.KEY_GAVE_UP).forEach { db.catalogMetaDao().delete(it) }
        db.catalogMetaDao().put(CatalogMetaEntry(CatalogSeed.KEY, "STARTED", 1L))
        val tdb = TranscriptDatabase.get(context)
        tdb.userSyncDao().reconcilePending(10_000).chunked(500).forEach { tdb.userSyncDao().clearReconcile(it) }
    }

    @After
    fun tearDown() {
        AppPreferences(context).setRecordingFolderUri(null)
        CatalogSeed.resetForTest()
    }

    @Test
    fun `only newly inserted names are queued, and a resume over a seeded catalog lists nothing for the sidecar check`() = runBlocking {
        dao.upsert(RecordingEntry(name(1), localUri = "content://kept/1", lastModified = 1L))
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
        CatalogSeed.markGaveUp(db, folderKey = "k")
        assertFalse(CatalogSeed.seeding.value)

        CatalogSeed.decide(db, folderKey = "k", now = 99 * hour) { enqueued++ }
        assertEquals("same folders: no new episode", 0, enqueued)
        assertFalse(CatalogSeed.seeding.value)

        CatalogSeed.decide(db, folderKey = "another folder", now = 99 * hour) { enqueued++ }
        assertEquals("a folder change starts again", 1, enqueued)

        CatalogSeed.markGaveUp(db, folderKey = "k")
        CatalogSeed.onPull(db) { enqueued++ }
        assertEquals("a pull starts again", 2, enqueued)
        CatalogSeed.decide(db, folderKey = "k", now = 99 * hour) { enqueued++ }
        assertEquals("and the give-up is forgotten", 3, enqueued)
    }

    @Test
    fun `after a cold start the seeding flag is read back from catalog_meta`() = runBlocking {
        CatalogSeed.resetForTest()
        assertFalse(CatalogSeed.seeding.value)

        CatalogSeed.restore(db, folderKey = "k")

        assertTrue(CatalogSeed.seeding.value)
    }
}
