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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #431 round 3: the reconcile queue clears a name only after EVERY configured folder was listed and read (N1/N4); a
 * block is "ours" by where it came from, so a tag removed while Drive was offline stays removed (N2), a tag is adopted even while
 * an unstar waits (N6), and a shared Drive's star is never erased by a revision collision (N5); a second write in one run
 * never makes "X (1).json" (N4).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserDataRound3Test {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private lateinit var io: FakeSidecarFolderIo
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val drive = "content://fake.drive/tree/drive%3ARec"
    private val tdb get() = TranscriptDatabase.get(context)
    private val names = mutableListOf<String>()
    private fun n(i: Int) = "2025011${i}_101010.000+0200_in_0501111${i}.ogg".also { names += it }
    private fun json(x: String) = x.substringBeforeLast('.') + ".json"
    private fun foreign(starred: Boolean, tags: List<String>, rev: Long, origin: String = "other-phone") =
        """{"callvault":{"version":2,"user":{"schema":1,"starred":$starred,"tags":[${tags.joinToString(",") { "\"$it\"" }}],"rev":$rev,"updated_unix_ms":1,"origin":"$origin"}}}"""

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        io = FakeSidecarFolderIo()
        UserSidecar.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(null)
        tdb.userSyncDao().all().forEach { tdb.userSyncDao().deleteFor(it.displayName) }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        names.forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE); RecordingCatalog.removeName(context, it, CascadeReason.USER_DELETE) }
        AppPreferences(context).setDriveFolderUri(null)
    }

    private fun bothModeCall(x: String) = runBlocking {
        AppPreferences(context).setDriveFolderUri(Uri.parse(drive))
        io.put(device, x, "audio"); io.put(drive, x, "audio")
        RecordingCatalog.recordLocal(context, x, Uri.parse("$device/document/$x"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)
        RecordingCatalog.markDrive(context, x, Uri.parse("$drive/document/$x"), 100L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
    }

    // ---- N1 / N4: cleared only after every folder was listed AND read
    @Test
    fun `a Drive-only star with Drive offline stays queued and is adopted on the next run`() = runBlocking {
        val x = n(1)
        AppPreferences(context).setDriveFolderUri(Uri.parse(drive))
        io.put(drive, x, "audio")
        io.put(drive, json(x), UserBlockFormat.write(null, UserBlock(null, true, emptyList(), 4, 0L)))
        RecordingCatalog.markDrive(context, x, Uri.parse("$drive/document/$x"), 100L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        io.failFolders += drive

        UserDataReconciler.reconcile(context, listOf(x), io)

        assertFalse("not adopted: Drive could not be read", tdb.favouriteDao().isFavourite(x))
        assertTrue("and still queued", x in tdb.userSyncDao().reconcilePendingNames())

        io.failFolders.clear()
        UserDataReconciler.reconcile(context, emptyList(), io)

        assertTrue("adopted on the second run", tdb.favouriteDao().isFavourite(x))
        assertFalse(x in tdb.userSyncDao().reconcilePendingNames())
    }

    @Test
    fun `a read cap that falls between a call's two folders leaves it queued`() = runBlocking {
        val x = n(2)
        bothModeCall(x)
        io.put(device, json(x), UserBlockFormat.write(null, UserBlock(null, false, emptyList(), 1, 0L)))
        io.put(drive, json(x), UserBlockFormat.write(null, UserBlock(null, true, emptyList(), 2, 0L)))

        UserDataReconciler.reconcile(context, listOf(x), io, maxReads = 1)

        assertTrue("only one of its two sidecars was read", x in tdb.userSyncDao().reconcilePendingNames())
        UserDataReconciler.reconcile(context, emptyList(), io)
        assertTrue(tdb.favouriteDao().isFavourite(x))
    }

    // ---- N2: our own block is ours by origin
    @Test
    fun `a tag removed while Drive was offline does not come back from our own device block`() = runBlocking {
        val x = n(3)
        bothModeCall(x)
        TagRepository.add(context, x, "a"); TagRepository.add(context, x, "b")
        UserSidecar(context).writeFor(x)
        io.failWriteFolders += drive

        TagRepository.remove(context, x, "b")
        UserSidecar(context).writeFor(x)
        TagRepository.remove(context, x, "a")
        UserSidecar(context).writeFor(x)

        assertEquals(emptyList<String>(), tdb.tagDao().tagsFor(x))
    }

    @Test
    fun `a tag removed here is not adopted again from another phone's block still on Drive`() = runBlocking {
        val x = n(4)
        bothModeCall(x)
        TagRepository.add(context, x, "t")
        UserSidecar(context).writeFor(x)
        io.put(drive, json(x), foreign(false, listOf("t", "x"), 7))
        io.failWriteFolders += drive
        TagRepository.add(context, x, "u")
        UserSidecar(context).writeFor(x)
        assertTrue("x came from the other phone", "x" in tdb.tagDao().tagsFor(x))

        TagRepository.remove(context, x, "x")
        UserSidecar(context).writeFor(x)

        assertFalse("removed here, stays removed", "x" in tdb.tagDao().tagsFor(x))
    }

    // ---- N6: an unstar waiting does not block tag adoption
    @Test
    fun `a tag from another phone is adopted although an unstar is waiting for Drive`() = runBlocking {
        val x = n(5)
        bothModeCall(x)
        FavouriteRepository.add(context, x)
        UserSidecar(context).writeFor(x)
        FavouriteRepository.remove(context, x) // device written now, Drive left to the worker; the intent stays
        io.put(drive, json(x), foreign(false, listOf("theirs"), 9))

        UserSidecar(context).writeFor(x)

        assertTrue("theirs" in tdb.tagDao().tagsFor(x))
        assertFalse("the unstar still stands", tdb.favouriteDao().isFavourite(x))
    }

    // ---- N5: origin, not revision
    @Test
    fun `another phone's star with the same revision number is adopted, not erased`() = runBlocking {
        val x = n(6)
        io.put(device, x, "audio")
        RecordingCatalog.recordLocal(context, x, Uri.parse("$device/document/$x"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)
        TagRepository.add(context, x, "a")
        UserSidecar(context).writeFor(x)
        val ours = (UserBlockFormat.read(io.text(device, json(x))) as UserRead.Present).block
        io.put(device, json(x), foreign(true, listOf("a"), ours.rev))

        TagRepository.add(context, x, "b")
        UserSidecar(context).writeFor(x)

        assertTrue((UserBlockFormat.read(io.text(device, json(x))) as UserRead.Present).block.starred)
        assertTrue(tdb.favouriteDao().isFavourite(x))
    }

    // ---- N4 (general): a second write in one run
    @Test
    fun `a second write of the same call in one run never makes a copy named (1)`() = runBlocking {
        val x = n(7)
        io.put(device, x, "audio")
        RecordingCatalog.recordLocal(context, x, Uri.parse("$device/document/$x"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)
        FavouriteRepository.add(context, x)
        val session = UserSidecar.Session()
        val writer = UserSidecar(context)
        writer.writeFor(x, session = session)

        TagRepository.add(context, x, "t")
        writer.writeFor(x, session = session)

        assertEquals(emptyList<String>(), io.names(device).filter { it.contains("(1)") })
        assertEquals(listOf("t"), (UserBlockFormat.read(io.text(device, json(x))) as UserRead.Present).block.tags)
    }

    // ---- a star on this phone's own block is still kept unless the user unstarred (only an explicit unstar clears a star)
    @Test
    fun `a star on our own block is restored when the database lost it without an unstar`() = runBlocking {
        val x = n(8)
        io.put(device, x, "audio")
        RecordingCatalog.recordLocal(context, x, Uri.parse("$device/document/$x"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)
        FavouriteRepository.add(context, x)
        UserSidecar(context).writeFor(x)
        tdb.favouriteDao().deleteFor(x) // lost by something that is not the user's unstar: no intent in the ledger
        TagRepository.add(context, x, "t")

        UserSidecar(context).writeFor(x)

        assertTrue(tdb.favouriteDao().isFavourite(x))
        assertTrue((UserBlockFormat.read(io.text(device, json(x))) as UserRead.Present).block.starred)
    }

    @Test
    fun `reconciling a call whose own block is starred keeps the star the database lost`() = runBlocking {
        val x = n(9)
        io.put(device, x, "audio")
        RecordingCatalog.recordLocal(context, x, Uri.parse("$device/document/$x"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)
        FavouriteRepository.add(context, x)
        TagRepository.add(context, x, "t")
        UserSidecar(context).writeFor(x)
        tdb.favouriteDao().deleteFor(x)

        UserDataReconciler.reconcile(context, listOf(x), io)

        assertTrue(tdb.favouriteDao().isFavourite(x))
    }
}
