/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.DeviceFolderRescan
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.TwoFoldersProvider
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RepairPendingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.data.userdata.SafSidecarFolderIo
import com.baba.callvault.data.userdata.UserBlock
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.data.userdata.UserDataReconciler
import com.baba.callvault.data.userdata.UserRead
import com.baba.callvault.data.userdata.UserSidecar
import com.baba.callvault.system.storage.RetentionPolicy
import com.baba.callvault.system.storage.repair.RepairOutcome.Result
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G01 wiring of the 2.5.1 repair (design §6a "G01 wiring", E3; brief hunt rows), with the real Room databases, G01's
 * TranscriptRekey, RecordingSidecars, UserSidecar, UserDataReconciler and RecordingDeleter.deleteCopies. Only the audio work (copy,
 * repair, publish) is faked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OriginalRepairWiringTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authority = "repair.wiring"
    private val dev = "content://$authority/tree/dev"
    private val drive = "content://$authority/tree/drive"
    private val original = "20240101_101010.000+0200_in_0501111111.m4a"
    private val repaired = "20240101_101010.000+0200_in_0501111111 (repaired).m4a"
    private val io = FakeSidecarFolderIo()
    private val tdb get() = TranscriptDatabase.get(context)
    private val rdb get() = RecordingDatabase.get(context)

    private fun uri(root: String, name: String) = "content://$authority/tree/$root/document/$root%2F${android.net.Uri.encode(name)}"
    private fun jsonOf(n: String) = n.substringBeforeLast('.') + ".json"

    /** The phone's Env, with only the audio work faked: the copy, the repair and the folder publish. */
    private inner class TestEnv : OriginalRepairEnv(context, { false }) {
        override fun callActive() = false
        override fun freeBytes() = Long.MAX_VALUE
        override fun notice(kind: CutOffRepairRunner.Notice) = Unit
        override fun copyOriginal(uri: String, expectedSize: Long, dest: File, allowNonLocal: Boolean): OriginalRepairRunner.Copy {
            dest.writeBytes(ByteArray(expectedSize.toInt())); return OriginalRepairRunner.Copy.COPIED
        }
        override fun documentModifiedMs(uri: String): Long? = 1_000L
        override suspend fun repair(raw: File, out: File, original: RepairPendingEntry, documentModifiedMs: Long?, shouldStop: () -> Boolean): RepairOutcome {
            out.writeBytes(ByteArray(100)); return RepairOutcome(Result.REPAIRED_UNVERIFIED, output = out)
        }
        override fun publish(raw: File, out: File, name: String, mime: String, repairId: String, budgetMs: Long, shouldStop: () -> Boolean): RepairPublish.Result {
            RepairState.fields(raw)?.get(RepairPublish.KEY_REPAIRED)?.let { return RepairPublish.Result.Published(it, name, true) }
            TwoFoldersProvider.files += "dev/$name"
            io.put(dev, name, "audio")
            val u = uri("dev", name)
            RepairState.update(raw, mapOf(RepairPublish.KEY_REPAIRED to u, RepairPublish.KEY_REPAIRED_SIZE to "100", RepairPublish.KEY_PUBLISH_NAME to name))
            return RepairPublish.Result.Published(u, name, false)
        }
        override suspend fun handOffs(name: String, uri: String, mime: String) = Unit
    }

    @Before
    fun setUp(): Unit = runBlocking {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        UserSidecar.ioFactory = { io }
        AppPreferences(context).apply { setRecordingFolderUri(dev.toUri()); setDriveFolderUri(drive.toUri()) }
        clearAll()
        TwoFoldersProvider.files += listOf("dev/$original", "drive/$original")
        io.put(dev, original, "audio"); io.put(drive, original, "audio")
        rdb.recordingDao().upsert(RecordingEntry(original, localUri = uri("dev", original), driveUri = uri("drive", original), localSizeBytes = 100L, driveSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        tdb.transcriptDao().upsertTranscript(TranscriptEntry(original, TranscriptState.DONE, modelId = "m"))
        tdb.noteDao().upsertNote(RecordingNoteEntry(original, "ring back Friday", 1L))
        tdb.favouriteDao().add(original)
        tdb.tagDao().add(RecordingTagEntry(original, "work"))
        // The original's sidecars, as another install wrote them: a details file with a starred user block, and the .md.
        io.put(dev, jsonOf(original), UserBlockFormat.write("""{"direction": "in"}""", UserBlock("v1:100:k", true, listOf("work"), 1, 1, origin = "old-install")))
        io.put(dev, original.substringBeforeLast('.') + ".md", "# ring back Friday")
        rdb.repairDao().insertPendingIfAbsent(RepairPendingEntry(original, uri("dev", original), 100L, foundAt = 1L))
    }

    private suspend fun clearAll() {
        listOf(original, repaired).forEach {
            TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE)
            rdb.recordingDao().deleteByName(it)
            rdb.repairDao().deletePending(it)
            rdb.repairDao().deleteSuperseded(it)
            tdb.userSyncDao().deleteFor(it)
        }
        rdb.pendingUserDeleteDao().clear(rdb.pendingUserDeleteDao().names())
    }

    @After
    fun tearDown(): Unit = runBlocking {
        clearAll()
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        RepairLocks.unlock(RepairOriginals.lockFile(context, original))
    }

    private fun repairNow() = runBlocking { OriginalRepairRunner(TestEnv()).runOnce() }

    @Test
    fun `the repaired copy carries the transcript, star, tags and note, the sidecars are copied, and the original keeps its own`() = runBlocking {
        repairNow()
        assertTrue(tdb.favouriteDao().isFavourite(repaired))
        assertEquals(listOf("work"), tdb.tagDao().tagsFor(repaired))
        assertEquals("ring back Friday", tdb.noteDao().note(repaired)?.text)
        assertEquals(0, tdb.rekeyDao().userRowsFor(original))
        assertEquals("# ring back Friday", io.text(dev, repaired.substringBeforeLast('.') + ".md"))
        assertNotNull(io.text(dev, jsonOf(repaired)))
        assertNotNull("the original keeps its own .md", io.text(dev, original.substringBeforeLast('.') + ".md"))
        val origBlock = (UserBlockFormat.read(io.text(dev, jsonOf(original))) as UserRead.Present).block
        assertEquals(repaired, origBlock.supersededBy)
        assertNull("the repaired copy never inherits the mark", (UserBlockFormat.read(io.text(dev, jsonOf(repaired))) as UserRead.Present).block.supersededBy)
        assertNotNull(rdb.repairDao().findSuperseded(original))
        assertTrue("dev/$original" in TwoFoldersProvider.files)
    }

    @Test
    fun `the library leaves the superseded original out, and its catalog row stays`() = runBlocking {
        repairNow()
        val shown = RecordingsRepository.visibleRows(context, rdb.recordingDao().getAll()).map { it.displayName }
        assertEquals(listOf(repaired), shown)
        assertNotNull(rdb.recordingDao().findByName(original))
    }

    @Test
    fun `a rescan after the repair neither re-adds the original nor pairs it as a rename`() = runBlocking {
        repairNow()
        val listed = listOf(original, repaired).map { DeviceFolderRescan.Listed(it, uri("dev", it), 100L, 1_000L) }
        val plan = DeviceFolderRescan.plan(StorageTarget.LOCAL, listed, listed.map { it.name }.toSet(), rdb.recordingDao().getAll(), { true }, 10_000_000L)
        assertTrue(plan.add.isEmpty())
        assertTrue(plan.renames.isEmpty())
        assertTrue(plan.forgetCandidates.isEmpty())
    }

    @Test
    fun `the user sidecar writer leaves a superseded original's file alone, mark included`() = runBlocking {
        repairNow()
        tdb.userSyncDao().ensureDirty(original, 5L) // something dirtied the old name (a stray bump)
        val before = io.text(dev, jsonOf(original))
        assertEquals(UserSidecar.Outcome.NOTHING_TO_DO, UserSidecar(context, io).writeFor(original))
        assertEquals(before, io.text(dev, jsonOf(original)))
    }

    @Test
    fun `Delete the unplayable original removes exactly its stored device and Drive copies, and every bit of data stays on the repaired copy`() = runBlocking {
        repairNow()
        assertTrue(RepairOriginals.deleteOriginal(context, original))
        assertFalse("dev/$original" in TwoFoldersProvider.files)
        assertFalse("drive/$original" in TwoFoldersProvider.files)
        assertTrue("the repaired copy is untouched", "dev/$repaired" in TwoFoldersProvider.files)
        assertTrue(tdb.favouriteDao().isFavourite(repaired))
        assertEquals(listOf("work"), tdb.tagDao().tagsFor(repaired))
        assertEquals("ring back Friday", tdb.noteDao().note(repaired)?.text)
        assertNotNull(rdb.recordingDao().findByName(repaired))
        assertNull(rdb.recordingDao().findByName(original))
        assertNull("the mark goes with the original's last copy and row", rdb.repairDao().findSuperseded(original))
    }

    @Test
    fun `Delete the unplayable original is refused while the original's name holds data, and nothing is deleted`() = runBlocking {
        repairNow()
        tdb.noteDao().upsertNote(RecordingNoteEntry(original, "written after the move", 2L))
        assertFalse(RepairOriginals.deleteOriginal(context, original))
        assertTrue("dev/$original" in TwoFoldersProvider.files)
        assertTrue("drive/$original" in TwoFoldersProvider.files)
        assertEquals("written after the move", tdb.noteDao().note(original)?.text)
    }

    @Test
    fun `a stored copy the catalog no longer holds at that identity is never deleted`() = runBlocking {
        repairNow()
        // A new file took the device path (another size): not the copy the user saw.
        rdb.recordingDao().upsert(rdb.recordingDao().findByName(original)!!.copy(localSizeBytes = 555L))
        RepairOriginals.deleteOriginal(context, original)
        assertTrue("dev/$original" in TwoFoldersProvider.files)
        assertFalse("the Drive copy still matched and went", "drive/$original" in TwoFoldersProvider.files)
    }

    @Test
    fun `Drive-mode retention never lets the repaired copy go because of the original's Drive copy`() = runBlocking {
        repairNow()
        val rep = rdb.recordingDao().findByName(repaired)!!
        assertNotNull(rdb.recordingDao().findByName(original)!!.driveUri)
        assertFalse(RetentionPolicy.deviceCopyMayGo(StorageTarget.DRIVE, rep))
        assertFalse(RetentionPolicy.deviceCopyMayGo(StorageTarget.BOTH, rep))
    }

    @Test
    fun `after a reinstall the sidecars bring the mark back - the original hidden again and not starred, the repaired copy starred`() = runBlocking {
        repairNow()
        // A new phone: no database travelled, only the folders.
        clearAll()
        listOf(original, repaired).forEach { rdb.recordingDao().upsert(RecordingEntry(it, localUri = uri("dev", it), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED)) }
        UserDataReconciler.reconcile(context, listOf(original, repaired), io)
        assertNotNull("the superseded row is recreated from superseded_by", rdb.repairDao().findSuperseded(original))
        assertEquals(repaired, rdb.repairDao().findSuperseded(original)!!.repairedName)
        assertFalse("the unplayable original is not shown starred", tdb.favouriteDao().isFavourite(original))
        assertTrue("the repaired copy keeps the star", tdb.favouriteDao().isFavourite(repaired))
        assertEquals(listOf(repaired), RecordingsRepository.visibleRows(context, rdb.recordingDao().getAll()).map { it.displayName })
    }

    @Test
    fun `the player's Repair it queues the tapped copy with the user's consent, and only a catalogued copy`() = runBlocking {
        rdb.repairDao().deletePending(original)
        assertFalse(RepairOriginals.enqueueFromPlayer(context, original, "content://other/doc"))
        assertNull(rdb.repairDao().findPending(original))
        assertTrue(RepairOriginals.enqueueFromPlayer(context, original, uri("drive", original)))
        val e = rdb.repairDao().findPending(original)!!
        assertTrue(e.userAsked)
        assertEquals(uri("drive", original), e.localUri)
        assertEquals(100L, e.localSize)
    }

    @Test
    fun `Sounds right confirms and deletes nothing`() = runBlocking {
        repairNow()
        assertTrue(RepairOriginals.soundsRight(context, original))
        assertTrue(rdb.repairDao().findSuperseded(original)!!.confirmed)
        assertTrue("dev/$original" in TwoFoldersProvider.files)
        val rows = RepairOriginals.state(context)
        assertEquals(RepairOriginals.Kind.CONFIRMED, rows.single().kind)
        assertTrue(rows.single().hasCopies)
    }

    // ---- round 2, E2-1: every consumer leaves the superseded original out; a failed attempt never blocks or sticks

    @Test
    fun `auto-transcription never queues a superseded original`() = runBlocking {
        repairNow()
        val pending = com.baba.callvault.transcription.TranscriptionQueue.pending(context, limit = 0)
        assertFalse(original in pending)
    }

    @Test
    fun `a failed transcript that moved with the data is queued again, so the repaired copy transcribes`() = runBlocking {
        tdb.transcriptDao().upsertTranscript(TranscriptEntry(original, TranscriptState.FAILED, modelId = "m"))
        repairNow()
        assertEquals(TranscriptState.QUEUED, tdb.transcriptDao().findTranscript(repaired)?.state)
        assertTrue(repaired in com.baba.callvault.transcription.TranscriptionQueue.pending(context, limit = 0))
    }

    @Test
    fun `a failed attempt with no text under the original's name does not block Delete the unplayable original`() = runBlocking {
        repairNow()
        tdb.transcriptDao().upsertTranscript(TranscriptEntry(original, TranscriptState.FAILED, modelId = "m"))
        assertTrue(RepairOriginals.deleteOriginal(context, original))
        assertFalse("dev/$original" in TwoFoldersProvider.files)
    }

    @Test
    fun `the shared predicate leaves the superseded original out, and a display shows everything only on a failed read`() = runBlocking {
        repairNow()
        val rows = rdb.recordingDao().getAll()
        assertEquals(listOf(repaired), com.baba.callvault.data.recordings.SupersededOriginals.withoutOrNull(context, rows) { it.displayName }!!.map { it.displayName })
        assertEquals(listOf(repaired), com.baba.callvault.data.recordings.SupersededOriginals.withoutForDisplay(context, rows) { it.displayName }.map { it.displayName })
    }
}
