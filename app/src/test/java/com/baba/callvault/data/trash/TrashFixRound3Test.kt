/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.OwnPublishDrain
import com.baba.callvault.data.recordings.OwnPublishLedger
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.transcripts.CascadeReason
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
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

/**
 * Review fixes on the integrated trash (rv-trash-integrated-sf.md H1, M2, M3, M6), through the real trash, deleter, catalog and
 * transcripts databases and a provider with real folders. Same world as [RecordingTrashImplTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrashFixRound3Test {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val p = TrashTestProvider
    private val catalog get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val a = "20240101_101010.000+0200_in_0501111111.ogg"
    private val base = a.substringBeforeLast('.')
    private val trashDir = "dev/${TrashFolder.NAME}"
    private val day = TrashEntry.DAY_MS
    private val now = 100 * day
    private val key = TrashKey(a, TrashKind.RECORDING, now)
    private val store get() = RoomTrashStore(tdb)
    private lateinit var trash: RecordingTrashImpl

    private val settings = object : TrashSettings {
        override fun keepDays() = 30
        override fun setKeepDays(days: Int) = Unit
        override fun deleteDefault() = DeleteDefault.ASK
        override fun setDeleteDefault(value: DeleteDefault) = Unit
    }

    private fun seed(local: Boolean = true, drive: Boolean = true) = runBlocking {
        if (local) listOf(a, "$base.json", "$base.md").forEach { p.files["dev/$it"] = TrashTestProvider.Doc(100L, 1_000L) }
        if (drive) listOf(a, "$base.json", "$base.md").forEach { p.files["drive/$it"] = TrashTestProvider.Doc(100L, 1_000L) }
        catalog.upsert(
            RecordingEntry(
                a, localUri = if (local) p.uri("dev/$a").toString() else null, driveUri = if (drive) p.uri("drive/$a").toString() else null,
                localSizeBytes = if (local) 100L else null, driveSizeBytes = if (drive) 100L else null, lastModified = 1_000L,
                durationSeconds = 61L, fingerprint = "fp", origin = RecordingOrigin.RECORDED,
            ),
        )
        tdb.noteDao().upsertNote(RecordingNoteEntry(a, "note for $a", 1L))
    }

    private fun item() = RecordingItem(
        uri = p.uri("dev/$a"), displayName = a, sizeBytes = 100L, lastModified = 1_000L, direction = null, displayDate = null,
        startedAtMillis = null, number = null,
    )

    @Before
    fun setUp() {
        p.reset()
        Robolectric.setupContentProvider(TrashTestProvider::class.java, TrashTestProvider.AUTHORITY)
        AppPreferences(context).apply {
            setRecordingFolderUri(p.tree("dev"))
            setDriveFolderUri(p.tree("drive"))
        }
        listOf("dev", "drive").forEach {
            context.contentResolver.takePersistableUriPermission(p.tree(it), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        trash = RecordingTrashImpl(context, store, settings).also {
            it.clock = { now }
            it.freeBytes = { 1L shl 40 }
            it.onPhoneVolume = { true }
            it.onPhoneVolumeUri = { uri -> "/tree/dev/" in uri }
            it.freedNotice = { }
        }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        context.contentResolver.persistedUriPermissions.toList().forEach {
            context.contentResolver.releasePersistableUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        catalog.getAll().forEach { catalog.deleteByName(it.displayName) }
    }

    private suspend fun entry(name: String = a) = store.entriesFor(name).filter { it.kind == TrashKind.RECORDING }.maxByOrNull { it.trashedAt }

    @Test
    fun `H1 an empty whose data cascade fails keeps the entry EMPTYING, says FINISHING, and the drain removes the data`() = runBlocking {
        seed()
        trash.trash(listOf(item()))
        mockkObject(RecordingExtrasRepository)
        coEvery { RecordingExtrasRepository.deleteFor(any(), any()) } throws IllegalStateException("database is locked")

        val outcome = trash.deleteForever(listOf(key))

        assertEquals(KeptReason.FINISHING, outcome.kept[key])
        assertTrue("never told as emptied", outcome.emptied.isEmpty())
        assertEquals("the entry still hides the call, and the drain picks it up", TrashState.EMPTYING, entry()!!.state)
        assertTrue("the files did go", p.files.keys.none { it.endsWith(a) })
        assertNull("no mark of a finished empty yet", TrashTombstones.all(context)[a])

        unmockkAll()
        trash.drain()

        assertNull(entry())
        assertNull("the user's note of a call deleted for good is gone", tdb.noteDao().note(a))
        assertEquals(now, TrashTombstones.all(context)[a])
    }

    @Test
    fun `M2 a restore with no phone copy and no Drive copy left says FilesGone and keeps the entry in the trash`() = runBlocking {
        seed(drive = false)
        trash.trash(listOf(item()))
        p.files.remove("$trashDir/$a") // the low-space step took the only phone copy

        assertEquals(RestoreResult.FilesGone, trash.restore(listOf(key)).results[key])

        assertEquals(TrashState.IN_TRASH, entry()!!.state)
        assertNull("nothing was listed back", catalog.findByName(a))
    }

    @Test
    fun `M3 a sidecar a restore could not move back is never adopted as an orphan, and the drain moves it back`() = runBlocking {
        seed()
        trash.trash(listOf(item()))
        p.refuseMove += "$trashDir/$base.md"

        assertTrue(trash.restore(listOf(key)).results[key] is RestoreResult.Restored)
        assertTrue(p.files.containsKey("$trashDir/$base.md"))

        trash.drain()
        assertNull("never an entry the timer would empty", entry("$base.md"))
        assertTrue("still where it was while it will not move", p.files.containsKey("$trashDir/$base.md"))

        p.refuseMove.clear()
        trash.drain()
        assertNull(entry("$base.md"))
        assertTrue("moved back beside its call", p.files.containsKey("dev/$base.md"))
        assertFalse(p.files.containsKey("$trashDir/$base.md"))
    }

    @Test
    fun `M6 a call emptied for good is not seeded back from an older untracked Drive document, but a newer one is`() = runBlocking {
        seed()
        trash.trash(listOf(item()))
        assertEquals(listOf(key), trash.deleteForever(listOf(key)).emptied)
        val leftover = RecordingEntry(a, driveUri = p.uri("drive/$a").toString(), driveSizeBytes = 100L, lastModified = now - day, origin = RecordingOrigin.DRIVE_SEEN)

        RecordingsRepository.seedBatchUnlessTrashed(context, listOf(leftover))
        assertNull("the upload that landed before the empty stays out of the library", catalog.findByName(a))

        RecordingsRepository.seedBatchUnlessTrashed(context, listOf(leftover.copy(lastModified = now + day)))
        assertNotNull("a document changed after the empty is a new call", catalog.findByName(a))
    }

    private suspend fun trashChildOfJoin(): String {
        seed(drive = false)
        val join = "joined.ogg"
        RecordingDatabase.get(context).mergePartDao().insertAll(listOf(MergePartEntry(join, 1, a, 0, 5, 0, 5, 1, 0, 0)))
        trash.trash(listOf(item()))
        assertNull(catalog.findByName(a))
        assertEquals(TrashState.IN_TRASH, entry()!!.state)
        return join
    }

    @Test
    fun parentExpiryPreservesRestorableChild() = runBlocking<Unit> {
        val join = trashChildOfJoin()
        RecordingDeleter.withDeleteLock { RecordingCatalog.removeName(context, join, CascadeReason.USER_DELETE) }
        assertTrue(trash.restore(listOf(key)).results[key] is RestoreResult.Restored)
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
        assertTrue(p.files.keys.containsAll(listOf("dev/$a", "dev/$base.md", "dev/$base.json")))
    }

    @Test
    fun childExpiryStillOwnsDeletion() = runBlocking<Unit> {
        val join = trashChildOfJoin()
        assertTrue(key in trash.deleteForever(listOf(key)).emptied)
        assertNull(tdb.noteDao().note(a))
        assertFalse(p.files.containsKey("$trashDir/$base.md"))
        assertEquals(1, RecordingDatabase.get(context).mergePartDao().partsOf(join).size)
        RecordingDeleter.withDeleteLock { RecordingCatalog.removeName(context, join, CascadeReason.USER_DELETE) }
        assertTrue(RecordingDatabase.get(context).mergePartDao().partsOf(join).isEmpty())
    }

    @Test
    fun textAloneDoesNotOwnHiddenChild() = runBlocking<Unit> {
        val join = trashChildOfJoin()
        val child = entry()!!
        assertTrue(store.remove(key))
        store.put(child.copy(kind = TrashKind.TRANSCRIPT, hidesName = false))
        RecordingDeleter.withDeleteLock { RecordingCatalog.removeName(context, join, CascadeReason.USER_DELETE) }
        assertNull(tdb.noteDao().note(a))
    }

    @Test
    fun ledgerCannotRelistTrashedChild() = runBlocking<Unit> {
        seed(drive = false)
        trash.trash(listOf(item()))
        assertNull(catalog.findByName(a))
        try {
            assertTrue(OwnPublishLedger.append(context, a, RecordingOrigin.RECORDED, p.uri("dev/$a").toString()))
            OwnPublishDrain.lookupForTest = { OwnPublishDrain.Doc.Found(a, 100, 1000) }
            assertEquals(0, OwnPublishDrain.drain(context).recorded)
            assertNull(catalog.findByName(a))
        } finally {
            OwnPublishDrain.lookupForTest = null
            OwnPublishLedger.file(context).delete()
        }
    }
}
