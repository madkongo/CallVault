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
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.storage.DurableKeep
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BabApps #431 round 4, M1: an unreachable configured folder holds back only what it must. The reachable folder's calls are cleaned up
 * as before; the unreachable one's stay protected; a persistent state posts one card and one notice; removing the folder clears
 * the queue; a transient state shows nothing and retries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FolderPausedTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private lateinit var io: FakeSidecarFolderIo
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val drive = "content://fake.drive/tree/drive%3ARec"
    private val x = "20250111_101010.000+0200_in_0501111111.ogg"
    private val tdb get() = TranscriptDatabase.get(context)
    private val h = 60L * 60 * 1000
    private val t0 = 2_000_000_000_000L
    private val notAGrantLoss = FolderProbe { false }
    private val grantLost = FolderProbe { true }

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        io = FakeSidecarFolderIo()
        UserSidecar.ioFactory = { io }
        DurableKeep.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(Uri.parse(drive))
        tdb.userSyncDao().all().forEach { tdb.userSyncDao().deleteFor(it.displayName) }
        tdb.folderStateDao().allHealth().forEach { tdb.folderStateDao().deleteHealth(it.folderUri) }
        tdb.folderStateDao().purgeSettledChecks()
        io.put(device, x, "audio"); io.put(drive, x, "audio")
        RecordingCatalog.recordLocal(context, x, Uri.parse("$device/document/$x"), 100L, 1_000L, origin = RecordingOrigin.RECORDED)
        RecordingCatalog.markDrive(context, x, Uri.parse("$drive/document/$x"), 100L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    @After
    fun tearDown(): Unit = runBlocking {
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        DurableKeep.ioFactory = { SafSidecarFolderIo(it) }
        TranscriptCascade.deleteFor(context, listOf(x), CascadeReason.USER_DELETE)
        RecordingCatalog.removeName(context, x, CascadeReason.USER_DELETE)
        AppPreferences(context).setDriveFolderUri(null)
    }

    private fun posted() = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(FolderPausedNotice.NOTIFICATION_ID)

    private suspend fun protectedIn(folder: String): Boolean =
        DurableKeep.load(context, Uri.parse(folder))?.protects(x, 100L) { null } ?: true // a folder that cannot be listed deletes nothing

    @Test
    fun `with Drive unreadable, the device copy is cleaned up as before and the Drive copy stays protected`() = runBlocking {
        UserDataReconciler.enqueue(context, listOf(x))
        io.failFolders += drive

        UserDataReconciler.drain(context, io, probe = notAGrantLoss, now = t0)

        assertTrue("queued for Drive still", x in tdb.userSyncDao().reconcilePendingNames())
        io.failFolders.clear() // Drive can be listed again for the sweep, but the call was never checked there
        assertFalse("the reachable folder's call is not held back", protectedIn(device))
        assertTrue("the unreachable folder's copy is protected", protectedIn(drive))
    }

    @Test
    fun `a transient failure shows no card and no notice, and the retry still happens`() = runBlocking {
        UserDataReconciler.enqueue(context, listOf(x))
        io.failFolders += drive
        UserDataReconciler.drain(context, io, probe = notAGrantLoss, now = t0)
        UserDataReconciler.drain(context, io, probe = notAGrantLoss, now = t0 + 7 * h)

        assertTrue(FolderHealth.paused(context, t0 + 7 * h).isEmpty())
        assertNull(posted())
        io.failFolders.clear() // Drive comes back
        UserDataReconciler.drain(context, io, probe = notAGrantLoss, now = t0 + 8 * h)

        assertFalse("checked once Drive was readable", x in tdb.userSyncDao().reconcilePendingNames())
        assertTrue(tdb.folderStateDao().allHealth().isEmpty())
    }

    @Test
    fun `a persistent state posts one card and one notice, once per episode`() = runBlocking {
        UserDataReconciler.enqueue(context, listOf(x))
        io.failFolders += drive
        for (i in 0..12) UserDataReconciler.drain(context, io, probe = notAGrantLoss, now = t0 + i * 6 * h) // 72 hours, every 6

        val paused = FolderHealth.paused(context, t0 + 72 * h)
        assertEquals(1, paused.size)
        assertTrue(paused.single().isDriveFolder)
        assertEquals(1, paused.single().openCalls)
        assertNotNull("the notice is posted", posted())
        context.getSystemService(NotificationManager::class.java).cancelAll()

        FolderHealth.refresh(context, t0 + 80 * h)
        UserDataReconciler.drain(context, io, probe = notAGrantLoss, now = t0 + 90 * h)

        assertNull("not posted a second time for the same episode", posted())
    }

    @Test
    fun `a lost grant is persistent at once, and with the notification permission denied only the card shows`() = runBlocking {
        shadowOf(context as Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        UserDataReconciler.enqueue(context, listOf(x))
        io.failFolders += drive

        UserDataReconciler.drain(context, io, probe = grantLost, now = t0)

        assertEquals("the card has it", 1, FolderHealth.paused(context, t0).size)
        assertNull("no notice without the permission", posted())
    }

    @Test
    fun `removing the folder in Settings clears the queue and clean-up resumes on its own`() = runBlocking {
        UserDataReconciler.enqueue(context, listOf(x))
        io.failFolders += drive
        UserDataReconciler.drain(context, io, probe = grantLost, now = t0)
        assertNotNull(posted())

        AppPreferences(context).setDriveFolderUri(null)
        UserDataReconciler.drain(context, io, probe = grantLost, now = t0 + h)

        assertFalse(x in tdb.userSyncDao().reconcilePendingNames())
        assertTrue(FolderHealth.paused(context, t0 + h).isEmpty())
        assertTrue("its state is dropped", tdb.folderStateDao().allHealth().isEmpty())
        assertNull("and the notice is withdrawn", posted())
        assertFalse(protectedIn(device))
    }

    @Test
    fun `a different folder connected in its place starts unchecked`() = runBlocking {
        UserDataReconciler.enqueue(context, listOf(x))
        UserDataReconciler.drain(context, io, probe = notAGrantLoss, now = t0)
        assertTrue("checked in both, so it left the queue", tdb.userSyncDao().reconcilePendingNames().isEmpty())
        UserDataReconciler.enqueue(context, listOf(x)) // queued again (a rescan)
        val other = "content://fake.drive/tree/other%3AFolder"
        AppPreferences(context).setDriveFolderUri(Uri.parse(other))
        io.failFolders += other

        UserDataReconciler.drain(context, io, probe = notAGrantLoss, now = t0 + h)

        assertTrue("the new folder has not checked it", x in tdb.userSyncDao().reconcilePendingNames())
        assertTrue(tdb.folderStateDao().checkedNames(other).isEmpty())
    }

    @Test
    fun `a read that fails or a provider still loading leaves the call unchecked`() = runBlocking {
        io.put(drive, "20250111_101010.000+0200_in_0501111111.json", null) // listed, but cannot be read right now
        UserDataReconciler.enqueue(context, listOf(x))

        UserDataReconciler.drain(context, io, probe = notAGrantLoss, now = t0)

        assertTrue(x in tdb.userSyncDao().reconcilePendingNames())
        assertEquals(listOf(device), tdb.folderStateDao().allChecks().map { it.folderUri })
    }

    @Test
    fun `a stale star of ours in a folder that was not written at the unstar does not come back`() = runBlocking {
        FavouriteRepository.add(context, x)
        UserSidecar(context).writeFor(x) // our starred block lands in both folders
        AppPreferences(context).setDriveFolderUri(null) // the Drive folder is detached
        FavouriteRepository.remove(context, x)
        UserSidecar(context).writeFor(x) // device now says unstarred; Drive keeps the old starred block of ours
        AppPreferences(context).setDriveFolderUri(Uri.parse(drive)) // reconnected: the stale block is there again

        UserSidecar(context).writeFor(x)

        assertFalse("the removed star stays removed", tdb.favouriteDao().isFavourite(x))
        // Nothing is marked any more, so our own user-only file is removed from Drive too (or, if it stayed, it is not starred).
        val driveText = io.text(drive, "20250111_101010.000+0200_in_0501111111.json")
        assertTrue(driveText == null || !(UserBlockFormat.read(driveText) as UserRead.Present).block.starred)
    }
}
