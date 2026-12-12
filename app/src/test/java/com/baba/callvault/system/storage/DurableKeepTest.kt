/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.ForgottenRecordings
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.data.userdata.UserBlock
import com.baba.callvault.data.userdata.UserBlockFormat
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
import org.robolectric.annotation.Config

/** BabApps #431 section 4: each of the six reasons a file is protected from the clean-up, and the fail-safe. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DurableKeepTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private val folder = "content://fake.docs/tree/primary%3ARec"
    private lateinit var io: FakeSidecarFolderIo
    private val tdb get() = TranscriptDatabase.get(context)
    private val used = mutableListOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        io = FakeSidecarFolderIo()
        DurableKeep.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(folder))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        DurableKeep.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
        used.forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        ForgottenRecordings.all(context).forEach {
            TranscriptCascade.deleteFor(context, listOf(it.key), CascadeReason.USER_DELETE)
            ForgottenRecordings.remove(context, it.key)
        }
        AppPreferences(context).setRecordingFolderUri(null)
    }

    private fun name(n: Int) = "2026010${n}_101010.000+0200_in_050111111$n.ogg".also { used += it }

    private fun sidecar(audio: String, block: UserBlock) =
        io.put(folder, audio.substringBeforeLast('.') + ".json", UserBlockFormat.write(null, block))

    private fun starredBlock(key: String? = null) = UserBlock(key, true, emptyList(), 1, 0L)

    private suspend fun keep(): DurableKeep = DurableKeep.load(context, Uri.parse(folder))!!

    @Test
    fun `a - a name in the database star set is protected`() = runBlocking {
        val n = name(1)
        tdb.favouriteDao().add(n)

        assertTrue(keep().protects(n, 10L) { null })
        assertFalse(keep().protects(name(2), 10L) { null })
    }

    @Test
    fun `b - the sidecar of the same name says starred and its key matches, or cannot be checked`() = runBlocking {
        val n = name(1)
        sidecar(n, starredBlock("v1:10:aaa"))

        assertTrue("key matches", keep().protects(n, 10L) { "v1:10:aaa" })
        assertTrue("key cannot be read", keep().protects(n, 10L) { null })
        assertFalse("other bytes under the name: the star belongs to the old file", keep().protects(n, 10L) { "v1:10:zzz" })
    }

    @Test
    fun `b - a sidecar with no key still protects its file`() = runBlocking {
        val n = name(1)
        sidecar(n, starredBlock(null))

        assertTrue(keep().protects(n, 10L) { "v1:10:anything" })
    }

    @Test
    fun `c - a starred sidecar anywhere in the folder with this file's content key protects a renamed file, hashed only on a size match`() = runBlocking {
        sidecar(name(1), starredBlock("v1:2048:keyhash"))
        var hashed = 0

        assertTrue("same size and key: the renamed file", keep().protects(name(2), 2048L) { hashed++; "v1:2048:keyhash" })
        assertEquals(1, hashed)
        assertFalse("another size is never hashed", keep().protects(name(3), 999L) { hashed++; "v1:2048:keyhash" })
        assertEquals("the file was not read for a different size", 1, hashed)
        assertFalse("same size, other bytes", keep().protects(name(4), 2048L) { "v1:2048:other" })
        assertTrue("a key that cannot be read protects", keep().protects(name(5), 2048L) { null })
    }

    @Test
    fun `d - the size of a parked starred record protects a file nothing found again`() = runBlocking {
        val parkedName = name(1)
        RecordingCatalog.recordLocal(context, parkedName, Uri.parse("content://fake/$parkedName"), 777L, 5L, origin = RecordingOrigin.RECORDED)
        tdb.noteDao().upsertNote(RecordingNoteEntry(parkedName, "n"))
        tdb.favouriteDao().add(parkedName)
        val entry = RecordingEntry(parkedName, localUri = "content://fake/$parkedName", localSizeBytes = 777L, lastModified = 5L, origin = RecordingOrigin.RECORDED)
        assertNotNull("parked", ForgottenRecordings.park(context, entry))
        assertFalse("the star moved to the parked key", tdb.favouriteDao().isFavourite(parkedName))

        assertTrue(keep().protects(name(2), 777L) { null })
        assertFalse(keep().protects(name(3), 778L) { null })
    }

    @Test
    fun `e - an unreadable sidecar of the same base protects its file, whatever it is`() = runBlocking {
        val torn = name(1)
        val gone = name(2)
        val newer = name(3)
        io.put(folder, torn.substringBeforeLast('.') + ".json", """{"callvault":{"user":{"star""")
        io.put(folder, gone.substringBeforeLast('.') + ".json", null)
        io.put(folder, newer.substringBeforeLast('.') + ".json", """{"callvault":{"user":{"schema":9,"starred":false}}}""")

        val k = keep()
        assertTrue(k.protects(torn, 10L) { "v1:10:x" })
        assertTrue(k.protects(gone, 10L) { "v1:10:x" })
        assertTrue(k.protects(newer, 10L) { "v1:10:x" })
        assertFalse(k.protects(name(4), 10L) { "v1:10:x" })
    }

    @Test
    fun `f - a dirty ledger row ignores a stale starred sidecar, the database wins`() = runBlocking {
        val unstarred = name(1)
        val starred = name(2)
        sidecar(unstarred, starredBlock("v1:10:k1")) // stale: the user has unstarred since
        sidecar(starred, UserBlock("v1:10:k2", false, emptyList(), 1, 0L)) // stale the other way
        tdb.userSyncDao().ensure(unstarred, 0L); tdb.userSyncDao().bump(unstarred, 1L)
        tdb.userSyncDao().setUnstarIntent(unstarred, true) // the user's own unstar: only this lets the database win over a starred file
        tdb.userSyncDao().ensure(starred, 0L); tdb.userSyncDao().bump(starred, 1L)
        tdb.favouriteDao().add(starred)

        val k = keep()
        assertFalse("the pending unstar is not undone by the old file", k.protects(unstarred, 10L) { "v1:10:k1" })
        assertTrue("a pending star is protected", k.protects(starred, 10L) { "v1:10:k2" })
    }

    @Test
    fun `a merely dirty row is not an unstar - the starred sidecar still protects`() = runBlocking {
        val n = name(1)
        sidecar(n, starredBlock("v1:10:k1"))
        tdb.userSyncDao().ensure(n, 0L); tdb.userSyncDao().bump(n, 1L) // a tag change, say; no unstar intent

        assertTrue(keep().protects(n, 10L) { "v1:10:k1" })
    }

    @Test
    fun `g - a call whose sidecar has not been compared with the database yet is protected`() = runBlocking {
        val n = name(1)
        tdb.userSyncDao().enqueueNew(n, 0L)

        assertTrue(keep().protects(n, 10L) { null })
    }

    @Test
    fun `a listing that fails or is still loading yields no keep, so nothing is deleted in that folder`() = runBlocking {
        io.failList = true

        assertNull(DurableKeep.load(context, Uri.parse(folder)))
    }

    @Test
    fun `no folder set is a keep with no sidecars`() = runBlocking {
        val n = name(1)
        tdb.favouriteDao().add(n)

        val k = DurableKeep.load(context, null)!!

        assertTrue(k.protects(n, 1L) { null })
    }

    @Test
    fun `only changed sidecars are read again - the second load reads none`() = runBlocking {
        sidecar(name(1), starredBlock("v1:10:a"))
        sidecar(name(2), UserBlock("v1:10:b", false, emptyList(), 1, 0L))
        keep()
        val after = io.reads

        keep()

        assertEquals("every sidecar came from the cache", after, io.reads)
    }
}
