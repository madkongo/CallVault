/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.data.transcripts.TagRepository
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #431 round 2, H1: no star is lost because a pass ran out of reads. The reconcile is a persisted queue drained to the
 * end, a write never overwrites a star it has not reconciled, and only a real in-app unstar clears a sidecar's star.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ResumableReconcileTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private lateinit var io: FakeSidecarFolderIo
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val drive = "content://fake.drive/tree/drive%3ARec"
    private val tdb get() = TranscriptDatabase.get(context)
    private val names = mutableListOf<String>()

    private fun name(i: Int) = "2025%02d%02d_1010%02d.000+0200_in_050%04d.ogg".format(1 + i % 12, 1 + i % 28, i % 60, i).also { names += it }
    private fun json(n: String) = n.substringBeforeLast('.') + ".json"

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        io = FakeSidecarFolderIo()
        UserSidecar.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(null)
        RecordingDatabase.get(context).recordingDao().getAll().forEach { RecordingDatabase.get(context).recordingDao().deleteByName(it.displayName) }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        names.forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        RecordingDatabase.get(context).recordingDao().getAll().forEach { RecordingDatabase.get(context).recordingDao().deleteByName(it.displayName) }
        AppPreferences(context).setDriveFolderUri(null)
    }

    private fun entry(n: String) = RecordingEntry(n, localUri = "$device/document/$n", localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED)

    @Test
    fun `a reinstall with 600 sidecars and 40 starred restores all 40, however many reads one pass may make`() = runBlocking {
        val all = (0 until 600).map { name(it) }
        val starred = all.filterIndexed { i, _ -> i % 15 == 0 }
        assertEquals(40, starred.size)
        all.forEach { n ->
            io.put(device, n, "audio")
            io.put(device, json(n), UserBlockFormat.write(null, UserBlock(null, n in starred, emptyList(), 3, 0L)))
        }

        seedAndCheck(context, all.map(::entry))
        var rounds = 0
        while (UserSidecarBackfill.runBatches(context).moreWaiting && rounds++ < 20) Unit
        UserSidecarBackfill.runBatches(context)
        // A WorkManager worker queued by the seeding (another test class in this JVM may have initialised WorkManager) can still be
        // finishing its own pass on another thread: wait for it, bounded, instead of racing it.
        val deadline = System.currentTimeMillis() + 30_000L
        while (System.currentTimeMillis() < deadline && !starred.all { tdb.favouriteDao().isFavourite(it) }) { Thread.sleep(100); UserSidecarBackfill.runBatches(context) }

        starred.forEach { assertTrue("$it starred again", tdb.favouriteDao().isFavourite(it)) }
        assertEquals("and only those 40 of the 600", 40, all.count { tdb.favouriteDao().isFavourite(it) })
    }

    @Test
    fun `a tag change on a call not yet reconciled keeps the star the sidecar holds`() = runBlocking {
        val n = name(1)
        io.put(device, n, "audio")
        io.put(device, json(n), UserBlockFormat.write(null, UserBlock(null, true, emptyList(), 4, 0L)))
        RecordingCatalog.recordLocal(context, n, Uri.parse("$device/document/$n"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)

        TagRepository.add(context, n, "work")
        UserSidecar(context).writeFor(n)

        val block = (UserBlockFormat.read(io.text(device, json(n))) as UserRead.Present).block
        assertTrue("the star on the file survives a tag change", block.starred)
        assertEquals(listOf("work"), block.tags)
        assertTrue("and it is in the database now", tdb.favouriteDao().isFavourite(n))
    }

    @Test
    fun `a star a second phone wrote to a shared Drive folder survives this phone's next write`() = runBlocking {
        AppPreferences(context).setDriveFolderUri(Uri.parse(drive))
        val n = name(2)
        io.put(device, n, "audio"); io.put(drive, n, "audio")
        RecordingCatalog.recordLocal(context, n, Uri.parse("$device/document/$n"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)
        RecordingCatalog.markDrive(context, n, Uri.parse("$drive/document/$n"), 100L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        TagRepository.add(context, n, "a")
        UserSidecar(context).writeFor(n) // this phone's last write: not starred, tag a
        // the other phone stars it on the shared folder, at a higher revision
        io.put(drive, json(n), UserBlockFormat.write(io.text(drive, json(n)), UserBlock(null, true, listOf("a"), 40, 5L)))

        TagRepository.add(context, n, "b")
        UserSidecar(context).writeFor(n)

        listOf(device, drive).forEach { folder ->
            val block = (UserBlockFormat.read(io.text(folder, json(n))) as UserRead.Present).block
            assertTrue("starred in $folder", block.starred)
            assertEquals(listOf("a", "b"), block.tags.sorted())
        }
    }

    @Test
    fun `only our own unstar clears a star - the in-app unstar still does`() = runBlocking {
        val n = name(3)
        io.put(device, n, "audio")
        RecordingCatalog.recordLocal(context, n, Uri.parse("$device/document/$n"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)
        FavouriteRepository.add(context, n)
        UserSidecar(context).writeFor(n)

        FavouriteRepository.remove(context, n)

        assertFalse(tdb.favouriteDao().isFavourite(n))
        assertTrue("our own file is cleared by our own unstar", io.text(device, json(n)) == null || !(UserBlockFormat.read(io.text(device, json(n))) as UserRead.Present).block.starred)
    }

    @Test
    fun `a user-only file another phone wrote is not deleted by an empty block of ours`() = runBlocking {
        val n = name(4)
        io.put(device, n, "audio")
        RecordingCatalog.recordLocal(context, n, Uri.parse("$device/document/$n"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)
        // the other phone's file: not starred, one tag of its own, a revision this phone never wrote
        io.put(device, json(n), UserBlockFormat.write(null, UserBlock(null, false, listOf("theirs"), 77, 5L)))
        tdb.userSyncDao().ensure(n, 0L); tdb.userSyncDao().bump(n, 1L) // ours is dirty with nothing in it

        UserSidecar(context).writeFor(n)

        assertNotNull("not ours to delete", io.text(device, json(n)))
    }
}
