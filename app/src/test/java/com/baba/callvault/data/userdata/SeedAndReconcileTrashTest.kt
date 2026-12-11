/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.system.storage.DurableKeep
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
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

/**
 * #539 part B: the catalog seed never seeds a trashed call back (by name or by a document the trash holds), and the sidecar reconcile
 * never applies a trashed call's block (its star, tags or manifest) while it is in the trash; it stays queued for after a restore. An
 * unreadable trash does neither for anything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeedAndReconcileTrashTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val trashed = "20250111_101010.000+0200_in_0501111111.ogg"
    private val kept = "20250111_111010.000+0200_in_0502222222.ogg"
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val io = FakeSidecarFolderIo()
    private val tdb get() = TranscriptDatabase.get(context)

    private fun item(name: String, uri: String = "$device/document/$name") =
        RecordingsRepository.RecordingItem(uri.toUri(), name, 10L, 1L, direction = null, displayDate = null, startedAtMillis = null, number = null)

    @Before
    fun setUp(): Unit = runBlocking {
        UserSidecar.ioFactory = { io }
        DurableKeep.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(null)
        listOf(trashed, kept).forEach { io.put(device, it, "audio"); io.put(device, it.substringBeforeLast('.') + ".json", "{}") }
    }

    @After
    fun tearDown() {
        unmockkAll()
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        DurableKeep.ioFactory = { SafSidecarFolderIo(it) }
    }

    // ---- the seed

    @Test
    fun `the seed leaves out a trashed name and a document the trash holds`() {
        val other = "$device/document/elsewhere.ogg"
        val snapshot = TrashedKeys.Snapshot(setOf(trashed), setOf(RecordingDeleter.keyOf(other.toUri())))

        val plan = RecordingsRepository.seedPlan(StorageTarget.LOCAL, device.toUri(), null, driveAllowed = false, trash = snapshot) {
            listOf(item(trashed), item(kept), item("renamed.ogg", other))
        }

        assertEquals(listOf(kept), plan.rows.map { it.displayName })
    }

    @Test
    fun `an unreadable trash seeds nothing and leaves both parts unknown, so the seed tries again`() = runBlocking {
        mockkObject(TrashedKeys)
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns null

        val plan = RecordingsRepository.seedPlan(context)

        assertTrue(plan.rows.isEmpty())
        assertEquals(listOf(com.baba.callvault.data.recordings.SeedPlan.TRASH_UNREADABLE), plan.unknownParts)
    }

    // ---- the sidecar reconcile

    @Test
    fun `a trashed call's details block is not read or applied, and it stays queued`() = runBlocking {
        mockkObject(TrashedKeys)
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns TrashedKeys.Snapshot(setOf(trashed), emptySet())
        UserDataReconciler.enqueue(context, listOf(trashed, kept))

        UserDataReconciler.drain(context, io, probe = FolderProbe { false })

        assertEquals("only the kept call's sidecar was read", 1, io.reads)
        assertEquals(listOf(trashed), tdb.userSyncDao().reconcilePendingNames())
    }

    @Test
    fun `an unreadable trash reads and applies nothing`() = runBlocking {
        mockkObject(TrashedKeys)
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns null
        UserDataReconciler.enqueue(context, listOf(trashed, kept))

        val report = UserDataReconciler.drain(context, io, probe = FolderProbe { false })

        assertEquals(0, io.reads)
        assertEquals(2, report.deferred)
    }

    // ---- round 2: the seed re-checks the trash right before each write

    private fun row(name: String) = com.baba.callvault.data.recordings.db.RecordingEntry(
        name, localUri = "$device/document/$name", localSizeBytes = 10L, lastModified = 1L,
        origin = com.baba.callvault.data.recordings.db.RecordingOrigin.FOUND,
    )

    @Test
    fun `a seed batch leaves out a call trashed after the plan was made`() = runBlocking {
        mockkObject(TrashedKeys)
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns TrashedKeys.Snapshot(setOf(trashed), emptySet())

        val written = RecordingsRepository.seedBatchUnlessTrashed(context, listOf(row(trashed), row(kept)))

        assertEquals(listOf(kept), written)
        assertEquals(null, com.baba.callvault.data.recordings.db.RecordingDatabase.get(context).recordingDao().findByName(trashed))
    }

    @Test
    fun `a seed batch with the trash unreadable writes nothing`() = runBlocking {
        mockkObject(TrashedKeys)
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns null

        assertEquals(null, RecordingsRepository.seedBatchUnlessTrashed(context, listOf(row(kept))))
        assertEquals(null, com.baba.callvault.data.recordings.db.RecordingDatabase.get(context).recordingDao().findByName(kept))
    }

    // ---- review M9: an unreadable trash must not use up the seed's tries

    @Test
    fun `an unreadable trash waits without a counted try, so it never ends the seed`() = runBlocking {
        val db = com.baba.callvault.data.recordings.db.RecordingDatabase.get(context)
        val meta = db.catalogMetaDao()
        try {
            meta.put(com.baba.callvault.data.recordings.db.CatalogMetaEntry(com.baba.callvault.data.recordings.CatalogSeed.KEY, "STARTED", 1L))
            meta.put(com.baba.callvault.data.recordings.db.CatalogMetaEntry(com.baba.callvault.data.recordings.CatalogSeed.KEY_TRIES, "4", 1L))
            mockkObject(TrashedKeys)
            coEvery { TrashedKeys.snapshotOrNull(any()) } returns null
            fun run(plan: com.baba.callvault.data.recordings.SeedPlan) =
                com.baba.callvault.data.recordings.CatalogSeedRun(context, plan = { plan }, inCall = { false }, check = {})

            // The plan read an unreadable trash; then a plan that was fine but whose batch met an unreadable trash.
            val unreadable = com.baba.callvault.data.recordings.SeedPlan(emptyList(), listOf(com.baba.callvault.data.recordings.SeedPlan.TRASH_UNREADABLE))
            assertEquals(com.baba.callvault.data.recordings.CatalogSeedRun.Outcome.RETRY, run(unreadable).run(attempt = 4))
            assertEquals(com.baba.callvault.data.recordings.CatalogSeedRun.Outcome.RETRY, run(com.baba.callvault.data.recordings.SeedPlan(listOf(row(kept)), emptyList())).run(attempt = 4))
            assertEquals("a try was counted", "4", meta.value(com.baba.callvault.data.recordings.CatalogSeed.KEY_TRIES))
        } finally {
            listOf(com.baba.callvault.data.recordings.CatalogSeed.KEY, com.baba.callvault.data.recordings.CatalogSeed.KEY_ATTEMPTED,
                com.baba.callvault.data.recordings.CatalogSeed.KEY_GAVE_UP, com.baba.callvault.data.recordings.CatalogSeed.KEY_TRIES).forEach { meta.delete(it) }
            com.baba.callvault.data.recordings.CatalogSeed.resetForTest()
        }
    }
}
