/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.ForgottenRecordings
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.db.SidecarCacheEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.data.userdata.UserBlock
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import com.baba.callvault.data.transcripts.db.RecordingTagDao
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.Assert.assertNull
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

/** #690 D16-D18: a call in a collection (any tag) is kept from the clean-up by every rule that keeps a starred one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DurableKeepMarksTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private val folder = "content://fake.docs/tree/primary%3ARec"
    private lateinit var io: FakeSidecarFolderIo
    private val tdb get() = TranscriptDatabase.get(context)
    private val cache get() = RecordingDatabase.get(context).sidecarCacheDao()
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
        if (TranscriptDatabase.exists(context)) {
            used.forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
            ForgottenRecordings.all(context).forEach {
                TranscriptCascade.deleteFor(context, listOf(it.key), CascadeReason.USER_DELETE)
                ForgottenRecordings.remove(context, it.key)
            }
        }
        cache.all().forEach { cache.deleteIds(listOf(it.docId)) }
        AppPreferences(context).setRecordingFolderUri(null)
    }

    private fun name(n: Int) = "2026010${n}_101010.000+0200_in_050111111$n.ogg".also { used += it }

    private fun sidecar(audio: String, block: UserBlock) =
        io.put(folder, audio.substringBeforeLast('.') + ".json", UserBlockFormat.write(null, block))

    private fun taggedBlock(key: String? = null) = UserBlock(key, false, listOf("Work"), 1, 0L)

    private suspend fun keep(): DurableKeep = DurableKeep.load(context, Uri.parse(folder))!!

    @Test
    fun `a - a name with only a database tag is protected, as a collection`() = runBlocking {
        val n = name(1)
        tdb.tagDao().add(RecordingTagEntry(n, "Work"))

        assertTrue(keep().protects(n, 10L) { null })
        assertEquals(DurableKeep.Why.COLLECTION, keep().whyProtects(n, 10L) { null })
    }

    @Test
    fun `f - a pending unstar does not undo a database tag`() = runBlocking {
        val n = name(1)
        sidecar(n, UserBlock("v1:10:k1", true, emptyList(), 1, 0L)) // stale star in the file
        tdb.userSyncDao().ensure(n, 0L); tdb.userSyncDao().bump(n, 1L)
        tdb.userSyncDao().setUnstarIntent(n, true)
        tdb.tagDao().add(RecordingTagEntry(n, "Work"))

        assertTrue("unstarred, but still in a collection", keep().protects(n, 10L) { "v1:10:k1" })
    }

    @Test
    fun `no transcripts database - a keep with no marks, and the database is not created`() = runBlocking {
        assertFalse(TranscriptDatabase.exists(context))

        val k = DurableKeep.load(context, null)

        assertNotNull(k)
        assertFalse(TranscriptDatabase.exists(context))
    }

    @Test
    fun `b and c - a sidecar with tags and no star protects its file by name, and a renamed file by content key`() = runBlocking {
        sidecar(name(1), taggedBlock("v1:2048:keyhash"))

        val k = keep()
        assertTrue("by name", k.protects(name(1), 2048L) { "v1:2048:keyhash" })
        assertTrue("renamed: same size and key", k.protects(name(2), 2048L) { "v1:2048:keyhash" })
        assertFalse(k.protects(name(3), 2048L) { "v1:2048:other" })
    }

    @Test
    fun `d - the size of a parked tagged record protects a file nothing found again`() = runBlocking {
        val parkedName = name(1)
        RecordingCatalog.recordLocal(context, parkedName, Uri.parse("content://fake/$parkedName"), 777L, 5L, origin = RecordingOrigin.RECORDED)
        tdb.noteDao().upsertNote(RecordingNoteEntry(parkedName, "n"))
        tdb.tagDao().add(RecordingTagEntry(parkedName, "Work"))
        val entry = RecordingEntry(parkedName, localUri = "content://fake/$parkedName", localSizeBytes = 777L, lastModified = 5L, origin = RecordingOrigin.RECORDED)
        assertNotNull("parked", ForgottenRecordings.park(context, entry))

        assertTrue(keep().protects(name(2), 777L) { null })
        assertFalse(keep().protects(name(3), 778L) { null })
    }

    @Test
    fun `an old-format cache row is never trusted and is deleted, while a current row marked by tags protects on a hit`() = runBlocking {
        val plain = name(1)
        val tagged = name(2)
        sidecar(plain, UserBlock("v1:10:p", false, emptyList(), 1, 0L))
        sidecar(tagged, taggedBlock("v1:10:t"))
        keep() // fills the cache with current-format rows
        val plainRow = cache.all().single { it.docId.endsWith(Uri.encode(plain.substringBeforeLast('.') + ".json")) }
        // What an older build wrote for the same file: unversioned, and claiming a star the file does not have.
        val oldId = plainRow.docId.removePrefix(DurableKeep.CACHE_PREFIX)
        cache.deleteIds(listOf(plainRow.docId))
        cache.upsertAll(listOf(SidecarCacheEntry(oldId, plainRow.lastModified, plainRow.size, true, null, 0)))
        val readsBefore = io.reads

        val k = keep()

        assertFalse("the old row's star is not believed", k.protects(plain, 10L) { "v1:10:p" })
        assertTrue("the tagged file's row protects without a read", k.protects(tagged, 10L) { "v1:10:t" })
        assertEquals("only the file whose row was old is read again", 1, io.reads - readsBefore)
        assertTrue("the old row is gone", cache.all().none { it.docId == oldId })
    }

    @Test
    fun `a second load over an unchanged folder reads no sidecar and keeps its rows`() = runBlocking {
        sidecar(name(1), taggedBlock("v1:10:a"))
        sidecar(name(2), UserBlock("v1:10:b", false, emptyList(), 1, 0L))
        keep()
        val rows = cache.all().map { it.docId }.toSet()
        val readsBefore = io.reads

        keep()

        assertEquals(0, io.reads - readsBefore)
        assertEquals(rows, cache.all().map { it.docId }.toSet())
        assertTrue("rows are written in the current \"k2:\" format", rows.isNotEmpty() && rows.all { it.startsWith("k2:") })
    }

    @Test
    fun `a collection list that cannot be read builds no keep, so nothing is deleted, and says so`() = runBlocking {
        val real = tdb
        real.tagDao().add(RecordingTagEntry(name(1), "Work"))
        val tags = mockk<RecordingTagDao>()
        coEvery { tags.allTagged() } throws IllegalStateException("disk")
        val broken = mockk<TranscriptDatabase>()
        every { broken.favouriteDao() } returns real.favouriteDao()
        every { broken.userSyncDao() } returns real.userSyncDao()
        every { broken.folderStateDao() } returns real.folderStateDao()
        every { broken.tagDao() } returns tags
        mockkObject(TranscriptDatabase.Companion)
        try {
            every { TranscriptDatabase.get(any()) } returns broken

            val keep = DurableKeep.load(context, null)

            assertNull("no keep: the run deletes nothing", keep)
            assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("keep: the collection (tag) list could not be read"))
        } finally {
            unmockkObject(TranscriptDatabase.Companion)
        }
    }
}
