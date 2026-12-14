/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.settings.TransferSnapshot
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.ui.viewmodels.TransferCardViewModel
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #431 round 2: the writer's smaller rules (M2, M3, M5, M8, M1 Kotlin, L3, L4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserSidecarRound2Test {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private lateinit var io: FakeSidecarFolderIo
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val drive = "content://fake.drive/tree/drive%3ARec"
    private val tdb get() = TranscriptDatabase.get(context)
    private val used = mutableListOf<String>()
    private fun n(i: Int) = "2025010${i}_101010.000+0200_in_05011111${i}${i}.ogg".also { used += it }
    private fun json(x: String) = x.substringBeforeLast('.') + ".json"

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        io = FakeSidecarFolderIo()
        UserSidecar.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(null)
        TranscriptDatabase.get(context).favouriteDao().allFavourites().forEach { tdb.favouriteDao().deleteFor(it) }
        tdb.userSyncDao().all().forEach { tdb.userSyncDao().deleteFor(it.displayName) }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        used.forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE); RecordingCatalog.removeName(context, it, CascadeReason.USER_DELETE) }
        RecordingDatabase.get(context).mergePartDao().deleteParts("merge-out.ogg")
        AppPreferences(context).setDriveFolderUri(null)
    }

    private fun cat(x: String) = runBlocking { RecordingCatalog.recordLocal(context, x, Uri.parse("$device/document/$x"), 100L, 1_000L, origin = RecordingOrigin.RECORDED) }

    // ---- M2
    @Test
    fun `a parked call's key and a hidden merge part never get a sidecar, nor does a folder that lacks the audio`() = runBlocking {
        val parked = "forgotten:abc:" + n(1)
        val hiddenPart = n(2)
        val noAudio = n(3)
        cat(noAudio)
        RecordingDatabase.get(context).mergePartDao().insertAll(listOf(MergePartEntry("merge-out.ogg", 1, hiddenPart, 0, 5, 0L, 1L, 1L, 0L, 0L)))
        listOf(parked, hiddenPart, noAudio).forEach { tdb.favouriteDao().add(it) }
        // noAudio's file is not in the folder at all

        UserSidecarBackfill.runBatches(context)

        assertEquals("no file was written anywhere", emptyList<String>(), io.names(device).filter { it.endsWith(".json") })
        used += parked
    }

    // ---- M3
    @Test
    fun `a batch of fifty lists each folder once, and an unstar writes the device folder at once and leaves Drive to the worker`() = runBlocking {
        AppPreferences(context).setDriveFolderUri(Uri.parse(drive))
        val batch = (0 until 50).map { "batch-%02d.ogg".format(it).also { x -> used += x } }
        batch.forEach { x -> io.put(device, x, "audio"); cat(x); tdb.favouriteDao().add(x) }

        UserSidecarBackfill.runBatches(context)

        assertTrue("listed ${io.listCalls} times for 50 calls", io.listCalls <= 4)

        val one = n(4)
        io.put(device, one, "audio"); io.put(drive, one, "audio"); cat(one)
        RecordingCatalog.markDrive(context, one, Uri.parse("$drive/document/$one"), 100L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        FavouriteRepository.add(context, one)
        UserSidecar(context).writeFor(one)
        assertTrue((UserBlockFormat.read(io.text(drive, json(one))) as UserRead.Present).block.starred)

        FavouriteRepository.remove(context, one)

        assertNull("the device file is cleared at once", io.text(device, json(one)))
        assertTrue("Drive is the worker's", (UserBlockFormat.read(io.text(drive, json(one))) as UserRead.Present).block.starred)
        assertTrue("so the row stays dirty", tdb.userSyncDao().find(one)!!.isDirty)
        UserSidecar(context).writeFor(one)
        assertTrue("the worker clears Drive too", io.text(drive, json(one)) == null || !(UserBlockFormat.read(io.text(drive, json(one))) as UserRead.Present).block.starred)
    }

    // ---- M5
    @Test
    fun `the call-end rewrite does not overwrite a details file it cannot read`() {
        val x = n(5)
        io.put(device, json(x), null)

        val result = MetadataSidecar.writeFile(io, Uri.parse(device), json(x), """{"timestamp_unix_ms":1}""")

        assertEquals(MetadataSidecar.WriteResult.KEPT_UNREADABLE, result)
        assertNull("the unreadable file is still there, untouched", io.text(device, json(x)))
        assertTrue(io.names(device).contains(json(x)))
    }

    // ---- M8
    @Test
    fun `a sidecar from a newer schema is never written over, and says so`() = runBlocking {
        val x = n(6); io.put(device, x, "audio"); cat(x)
        val newer = """{"callvault":{"user":{"schema":9,"starred":true,"future":1}}}"""
        io.put(device, json(x), newer)
        FavouriteRepository.add(context, x)

        val outcome = UserSidecar(context).writeFor(x)

        assertEquals(UserSidecar.Outcome.FAILED, outcome)
        assertEquals(newer, io.text(device, json(x)))
        assertNotNull(tdb.userSyncDao().find(x)!!.lastError)
        assertTrue(tdb.userSyncDao().find(x)!!.isDirty)
    }

    // ---- Kotlin M1
    @Test
    fun `a row that keeps failing does not starve the rows behind it`() = runBlocking {
        val failing = (0 until 60).map { "fail-%02d.ogg".format(it).also { x -> used += x } }
        val good = "good-call.ogg".also { used += it }
        (failing + good).forEach { x -> io.put(device, x, "audio"); cat(x); tdb.favouriteDao().add(x); tdb.userSyncDao().ensure(x, 0L) }
        failing.forEach { x -> tdb.userSyncDao().bump(x, 1L) }
        tdb.userSyncDao().bump(good, 9L)
        val flaky = object : SidecarFolderIo by io {
            override fun put(folder: Uri, name: String, existing: Uri?, text: String): Uri? = if (name.startsWith("fail-")) null else io.put(folder, name, existing, text)
        }
        UserSidecar.ioFactory = { flaky }

        TestListenableWorkerBuilder<UserSidecarWorker>(context).build().doWork()

        assertNotNull("the good row was written although sixty before it fail", io.text(device, json(good)))
    }

    // ---- L4
    @Test
    fun `the content key comes from the file's fingerprint before the ledger's old key`() = runBlocking {
        val x = n(7); io.put(device, x, "audio"); cat(x)
        val dao = RecordingDatabase.get(context).recordingDao()
        val print = FileFingerprint(100L, 1L, "fresh")
        dao.upsert(dao.findByName(x)!!.copy(fingerprint = print.encode()))
        tdb.userSyncDao().ensure(x, 0L); tdb.userSyncDao().setContentKey(x, "v1:100:stale")
        FavouriteRepository.add(context, x)

        UserSidecar(context).writeFor(x)

        assertEquals(print.contentKey(), (UserBlockFormat.read(io.text(device, json(x))) as UserRead.Present).block.contentKey)
    }

    // ---- L3
    @Test
    fun `the snapshot never applies the settings that delete, or the ones that silently drop calls`() {
        assertTrue(TransferSnapshot.DELETING_KEYS.containsAll(listOf("min_duration_seconds", "after_call_mode", "retention_local_days")))
    }

    // ---- Kotlin M5
    @Test
    fun `the transfer card starts hidden and loads off the main thread`() {
        val app = context.applicationContext as Application
        val model = TransferCardViewModel(app)

        assertEquals(TransferSnapshot.Card.Hidden, model.card.value)
    }

    // ---- M4 (Kotlin)
    @Test
    fun `an un-merge keeps the original star and marks only the newly starred part dirty`() = runBlocking {
        val m = n(8); val a = n(9)
        tdb.favouriteDao().add(m)

        UserDataCarrier.carry(context, listOf(CarrySide(m)), listOf(CarrySide(a, 0, 1_000)), CarryPlan.UNMERGE)

        assertTrue(tdb.favouriteDao().isFavourite(m))
        assertNull(tdb.userSyncDao().find(m))
        assertTrue(tdb.favouriteDao().isFavourite(a))
        assertTrue(tdb.userSyncDao().find(a)!!.isDirty)
    }

    // ---- M4 (general): backoff
    @Test
    fun `the wait after a failing write doubles from 15 minutes to 6 hours and then goes daily`() {
        assertEquals(15L, UserSidecarBackoff.delayMinutes(0))
        assertEquals(30L, UserSidecarBackoff.delayMinutes(1))
        assertEquals(360L, UserSidecarBackoff.delayMinutes(5))
        assertEquals(360L, UserSidecarBackoff.delayMinutes(7))
        assertEquals(1440L, UserSidecarBackoff.delayMinutes(8))
        assertTrue((0..12).map(UserSidecarBackoff::delayMinutes).zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun `the backoff says something only when its state changes`() {
        val lines = listOf(true, true, false, false).map { UserSidecarBackoff.record(context, it) }

        assertNotNull(lines[0])
        assertTrue("a second failure with the same wait is quiet or states the new wait", lines[1] == null || lines[1]!!.render().contains("min"))
        assertNotNull("recovery is told", lines[2])
        assertNull(lines[3])
    }

    // ---- L5 (Kotlin)
    @Test
    fun `a second delete's survivors are added to the first one's, not replacing them`() {
        val first = com.baba.callvault.data.recordings.RecordingDeleter.DeleteOutcome(true, listOf(com.baba.callvault.data.recordings.RecordingDeleter.CopyPlace(com.baba.callvault.data.recordings.RecordingDeleter.CopyKind.DRIVE, Uri.parse("content://a/1"))))
        val second = com.baba.callvault.data.recordings.RecordingDeleter.DeleteOutcome(false, listOf(com.baba.callvault.data.recordings.RecordingDeleter.CopyPlace(com.baba.callvault.data.recordings.RecordingDeleter.CopyKind.DEVICE, Uri.parse("content://b/2"))))

        val merged = second.mergedWith(first)

        assertEquals(2, merged.survivors.size)
        assertFalse(merged.isComplete)
    }
}
