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
import org.json.JSONObject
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

/**
 * BabApps #431 sections 2 and 3, end to end over the real databases: a star or a tag changes the ledger in the same
 * transaction, and the writer puts the user block beside each copy (details OFF: a user-only file, only for marked calls).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserSidecarWriteTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val drive = "content://fake.drive/tree/drive%3ARec"
    private val name = "20260901_143200.000+0300_out_5551234.ogg"
    private val json = "20260901_143200.000+0300_out_5551234.json"
    private lateinit var io: FakeSidecarFolderIo

    private val tdb get() = TranscriptDatabase.get(context)

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        io = FakeSidecarFolderIo()
        UserSidecar.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(null)
        AppPreferences(context).setWriteMetadataFileEnabled(false)
        io.put(device, name, "audio")
        RecordingCatalog.recordLocal(context, name, Uri.parse("$device/document/$name"), 4L, 1_000L, origin = RecordingOrigin.RECORDED)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        UserSidecar.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
        TranscriptCascade.deleteFor(context, listOf(name), CascadeReason.USER_DELETE)
        RecordingCatalog.removeName(context, name, CascadeReason.USER_DELETE)
        AppPreferences(context).setDriveFolderUri(null)
    }

    private fun block(folder: String = device): UserBlock = (UserBlockFormat.read(io.text(folder, json)) as UserRead.Present).block

    @Test
    fun `starring bumps the ledger in the same step and the writer puts a user-only file beside the call`() = runBlocking {
        FavouriteRepository.add(context, name)

        val dirty = tdb.userSyncDao().find(name)!!
        assertTrue("the ledger is ahead of the sidecar", dirty.isDirty)
        assertEquals(UserSidecar.Outcome.WRITTEN, UserSidecar(context).writeFor(name))

        assertTrue(block().starred)
        assertTrue("details are off, so the file is user-only", UserBlockFormat.isUserOnly(io.text(device, json)))
        assertFalse(tdb.userSyncDao().find(name)!!.isDirty)
    }

    @Test
    fun `tags are written, and a tag rename everywhere reaches every tagged call's ledger`() = runBlocking {
        TagRepository.add(context, name, "lawyer")
        UserSidecar(context).writeFor(name)
        assertEquals(listOf("lawyer"), block().tags)

        TagRepository.rename(context, "lawyer", "solicitor")
        assertTrue("the rename made the ledger dirty", tdb.userSyncDao().find(name)!!.isDirty)
        UserSidecar(context).writeFor(name)

        assertEquals(listOf("solicitor"), block().tags)
    }

    @Test
    fun `an unstar writes its sidecar at once, so the file stops protecting before anything can sweep`() = runBlocking {
        FavouriteRepository.add(context, name)
        UserSidecar(context).writeFor(name)
        assertTrue(block().starred)

        FavouriteRepository.remove(context, name)

        // The user-only file went with the last thing it said; the ledger is clean.
        assertNull("a user-only file with nothing in it is removed", io.text(device, json))
        assertFalse(tdb.userSyncDao().find(name)!!.isDirty)
    }

    @Test
    fun `a details file keeps its BCR keys and is never deleted when the user block empties`() = runBlocking {
        io.put(device, json, JSONObject().put("timestamp_unix_ms", 5).put("callvault", JSONObject().put("version", 1).put("near_channel", "A")).toString())
        FavouriteRepository.add(context, name)
        UserSidecar(context).writeFor(name)
        assertTrue(block().starred)
        assertEquals(5L, JSONObject(io.text(device, json)).getLong("timestamp_unix_ms"))

        FavouriteRepository.remove(context, name)

        val after = JSONObject(io.text(device, json)!!)
        assertEquals("the file is kept", 5L, after.getLong("timestamp_unix_ms"))
        assertEquals("A", after.getJSONObject("callvault").getString("near_channel"))
        assertFalse("the block now says not starred", block().starred)
    }

    @Test
    fun `a recording with a Drive copy gets the block beside that copy too`() = runBlocking {
        AppPreferences(context).setDriveFolderUri(Uri.parse(drive))
        io.put(drive, name, "audio")
        RecordingCatalog.markDrive(context, name, Uri.parse("$drive/document/$name"), 4L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        FavouriteRepository.add(context, name)

        UserSidecar(context).writeFor(name)

        assertTrue(block(device).starred)
        assertTrue(block(drive).starred)
    }

    @Test
    fun `a write that fails leaves the ledger dirty with the failure's class, never a message`() = runBlocking {
        FavouriteRepository.add(context, name)
        io.failWrite = true

        assertEquals(UserSidecar.Outcome.FAILED, UserSidecar(context).writeFor(name))

        val row = tdb.userSyncDao().find(name)!!
        assertTrue(row.isDirty)
        assertNotNull(row.lastError)
        io.failWrite = false
        assertEquals(UserSidecar.Outcome.WRITTEN, UserSidecar(context).writeFor(name))
        assertFalse(tdb.userSyncDao().find(name)!!.isDirty)
    }

    @Test
    fun `an unreadable existing sidecar is never overwritten blind`() = runBlocking {
        io.put(device, json, null) // cannot be read right now
        FavouriteRepository.add(context, name)

        assertEquals(UserSidecar.Outcome.FAILED, UserSidecar(context).writeFor(name))

        assertNull("still unreadable, untouched", io.text(device, json))
        assertTrue(tdb.userSyncDao().find(name)!!.isDirty)
    }

    @Test
    fun `a sidecar for other bytes is kept as an orphan found by its key, and the new block written`() = runBlocking {
        val oldKey = "v1:99:oldhasholdhasholdhash"
        io.put(device, json, UserBlockFormat.write(null, UserBlock(oldKey, true, listOf("old"), 4, 0L)))
        tdb.userSyncDao().ensure(name, 0L)
        tdb.userSyncDao().setContentKey(name, "v1:4:newhashnewhash")
        FavouriteRepository.add(context, name)

        UserSidecar(context).writeFor(name)

        assertEquals("v1:4:newhashnewhash", block().contentKey)
        val orphan = io.names(device).single { it.endsWith(".json") && it != json }
        assertEquals(oldKey, ((UserBlockFormat.read(io.text(device, orphan)) as UserRead.Present).block.contentKey))
    }

    @Test
    fun `the ledger follows a rename and is dirty so the sidecar is rewritten under the new name`() = runBlocking {
        FavouriteRepository.add(context, name)
        UserSidecar(context).writeFor(name)

        UserDataStore.onRenamed(context, name, "renamed.ogg")

        assertNull(tdb.userSyncDao().find(name))
        assertTrue(tdb.userSyncDao().find("renamed.ogg")!!.isDirty)
        tdb.userSyncDao().deleteFor("renamed.ogg")
    }

    @Test
    fun `data parked under a forgotten key leaves no ledger row and no sidecar of its own`() = runBlocking {
        FavouriteRepository.add(context, name)
        UserSidecar(context).writeFor(name)

        UserDataStore.onRenamed(context, name, "forgotten:abc:" + name)

        assertNull(tdb.userSyncDao().find(name))
        assertNull(tdb.userSyncDao().find("forgotten:abc:" + name))
        assertTrue("the old sidecar stays as an orphan, found by its key", io.text(device, json) != null)
    }

    @Test
    fun `an attach starts the ledger under the new name`() = runBlocking {
        // A device that has a transcripts database (onRenamed does nothing without one). This test used to get it from whatever
        // earlier test in the fork had opened it; with IsolatedDbRule each test starts without one (BabApps #470).
        tdb.userSyncDao().find("attached.ogg")
        UserDataStore.onRenamed(context, "forgotten:abc:" + name, "attached.ogg")

        assertTrue(tdb.userSyncDao().find("attached.ogg")!!.isDirty)
        tdb.userSyncDao().deleteFor("attached.ogg")
    }

    @Test
    fun `the catalog row is untouched by any of this`() = runBlocking {
        FavouriteRepository.add(context, name)
        UserSidecar(context).writeFor(name)

        assertNotNull(RecordingDatabase.get(context).recordingDao().findByName(name))
    }
}
