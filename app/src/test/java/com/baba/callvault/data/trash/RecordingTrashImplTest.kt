/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.LibraryRowActions.Page
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.system.storage.WaitingPolicy
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
 * #539 part A: the trash's file operations, through the real deleter, the real catalog and transcripts databases and a provider with
 * real folders. Only refusals, the free-space reading and the clock are scripted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingTrashImplTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val p = TrashTestProvider
    private val catalog get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val a = "20240101_101010.000+0200_in_0501111111.ogg"
    private val b = "20240102_101010.000+0200_in_0502222222.ogg"
    private val c = "20240103_101010.000+0200_in_0503333333.ogg"
    private val base = a.substringBeforeLast('.')
    private val trashDir = "dev/${TrashFolder.NAME}"
    private val day = TrashEntry.DAY_MS
    private val now = 100 * day

    private class FakeSettings(var days: Int) : TrashSettings {
        override fun keepDays() = days
        override fun setKeepDays(days: Int) { this.days = days }
        override fun deleteDefault() = DeleteDefault.ASK
        override fun setDeleteDefault(value: DeleteDefault) = Unit
    }

    private val settings = FakeSettings(30)
    private val store get() = RoomTrashStore(tdb)
    private lateinit var trash: RecordingTrashImpl
    private var clockNow = now
    private val notices = mutableListOf<Long>()

    private fun row(name: String, local: Boolean = true, drive: Boolean = true) = RecordingEntry(
        name, localUri = if (local) p.uri("dev/$name").toString() else null, driveUri = if (drive) p.uri("drive/$name").toString() else null,
        localSizeBytes = if (local) 100L else null, driveSizeBytes = if (drive) 100L else null, lastModified = 1_000L, durationSeconds = 61L,
        fingerprint = "fp", origin = RecordingOrigin.RECORDED,
    )

    private fun item(name: String) = RecordingItem(
        uri = p.uri("dev/$name"), displayName = name, sizeBytes = 100L, lastModified = 1_000L, direction = null, displayDate = null,
        startedAtMillis = null, number = null,
    )

    private fun seed(name: String, local: Boolean = true, drive: Boolean = true) = runBlocking {
        val nb = name.substringBeforeLast('.')
        if (local) listOf(name, "$nb.json", "$nb.md").forEach { p.files["dev/$it"] = TrashTestProvider.Doc(100L, 1_000L) }
        if (drive) listOf(name, "$nb.json", "$nb.md").forEach { p.files["drive/$it"] = TrashTestProvider.Doc(100L, 1_000L) }
        catalog.upsert(row(name, local, drive))
        tdb.noteDao().upsertNote(RecordingNoteEntry(name, "note for $name", 1L))
        tdb.favouriteDao().add(name)
        tdb.tagDao().add(RecordingTagEntry(name, "work"))
    }

    @Before
    fun setUp() {
        p.reset()
        Robolectric.setupContentProvider(TrashTestProvider::class.java, TrashTestProvider.AUTHORITY)
        AppPreferences(context).apply {
            setRecordingFolderUri(p.tree("dev"))
            setDriveFolderUri(p.tree("drive"))
        }
        grant("dev"); grant("drive")
        trash = RecordingTrashImpl(context, store, settings).also {
            it.clock = { clockNow }
            it.freeBytes = { 1L shl 40 }
            it.onPhoneVolume = { true }
            it.onPhoneVolumeUri = { uri -> "/tree/dev/" in uri }
            it.freedNotice = { bytes -> notices += bytes }
        }
        seed(a)
    }

    private fun grant(root: String) = context.contentResolver.takePersistableUriPermission(
        p.tree(root), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
    )

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        context.contentResolver.persistedUriPermissions.toList().forEach {
            context.contentResolver.releasePersistableUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        catalog.getAll().forEach { catalog.deleteByName(it.displayName) }
    }

    /** The newest RECORDING entry of [name] (a name can hold several, keyed by trashedAt). */
    private suspend fun entry(name: String = a) =
        store.entriesFor(name).filter { it.kind == TrashKind.RECORDING }.maxByOrNull { it.trashedAt }
    private val key = TrashKey(a, TrashKind.RECORDING, now)

    // --- trash ---

    @Test
    fun `trash moves the phone copy and its sidecars into the trash folder, marks the Drive copy, and drops only the catalog row`() = runBlocking {
        val outcome = trash.trash(listOf(item(a)))

        assertEquals(listOf(a), outcome.trashed)
        assertTrue(outcome.isComplete)
        assertEquals(setOf("$trashDir/$a", "$trashDir/$base.json", "$trashDir/$base.md"), p.files.keys.filter { it.startsWith("$trashDir/$base") }.toSet())
        assertTrue("the Drive copy and its sidecars are untouched", listOf(a, "$base.json", "$base.md").all { "drive/$it" in p.files })
        assertNull("the catalog row is dropped", catalog.findByName(a))
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
        assertTrue(tdb.favouriteDao().isFavourite(a))
        val e = entry()!!
        assertEquals(TrashState.IN_TRASH, e.state)
        assertTrue(e.hidesName)
        assertEquals(LocalPlacement.MOVED, e.localPlacement)
        assertEquals(p.uri("$trashDir/$a").toString(), e.trashLocalUri)
        assertEquals(p.uri("dev/$a").toString(), e.origLocalUri)
        assertEquals(100L to 1_000L, e.driveSize to e.driveModified)
        assertEquals(30, e.keepDays)
        assertEquals(now, e.trashedAt)
        assertEquals(row(a), TrashCatalogRow.decode(e.catalogJson))
        assertTrue(p.files.containsKey("$trashDir/${TrashFolder.NOMEDIA}"))
    }

    @Test
    fun `a trash row with no origin reads as UNKNOWN, never swept and never moved (BabApps #157)`() {
        val json = org.json.JSONObject(TrashCatalogRow.encode(row(a))).apply { remove("origin") }.toString()

        assertEquals(RecordingOrigin.UNKNOWN, TrashCatalogRow.decode(json)!!.origin)
        assertEquals(RecordingOrigin.UNKNOWN, TrashCatalogRow.decode(org.json.JSONObject(json).put("origin", "FROM_A_NEWER_BUILD").toString())!!.origin)
        assertEquals(RecordingOrigin.CONFIRMED, TrashCatalogRow.decode(org.json.JSONObject(json).put("origin", "CONFIRMED").toString())!!.origin)
    }

    @Test
    fun `F4 a provider without move marks the phone copy in place, never a copy`() = runBlocking {
        p.noMoveRoots += "dev"

        val outcome = trash.trash(listOf(item(a)))

        assertEquals(listOf(a), outcome.trashed)
        assertEquals(listOf(a), outcome.markedInPlace)
        assertTrue(p.files.containsKey("dev/$a"))
        assertTrue(p.files.keys.none { it.startsWith("$trashDir/$base") })
        assertEquals(LocalPlacement.MARKED, entry()!!.localPlacement)
        assertNull(catalog.findByName(a))
    }

    @Test
    fun `F5 a trash folder that cannot be made marks in place`() = runBlocking {
        p.refuseCreate += "dev"

        val outcome = trash.trash(listOf(item(a)))

        assertEquals(listOf(a), outcome.markedInPlace)
        assertEquals(LocalPlacement.MARKED, entry()!!.localPlacement)
        assertEquals(p.uri("dev/$a").toString(), entry()!!.currentLocalUri())
    }

    @Test
    fun `a phone copy the provider cannot answer for (SD card removed) is not trashed and nothing is touched`() = runBlocking {
        p.failQuery += "dev/$a"

        val outcome = trash.trash(listOf(item(a)))

        assertTrue(outcome.trashed.isEmpty())
        assertEquals(1, outcome.survivors.size)
        assertTrue(outcome.survivors.single().unknown)
        assertNull("no entry: nothing was journalled because nothing was done", entry())
        assertNotNull(catalog.findByName(a))
        assertTrue(p.moves.isEmpty())
    }

    @Test
    fun `a Drive copy the provider cannot answer for is not trashed either`() = runBlocking {
        p.failQuery += "drive/$a"

        val outcome = trash.trash(listOf(item(a)))

        assertTrue(outcome.trashed.isEmpty())
        assertEquals(RecordingDeleter.CopyKind.DRIVE, outcome.survivors.single().kind)
        assertNotNull(catalog.findByName(a))
        assertTrue(p.moves.isEmpty())
    }

    @Test
    fun `a precondition that says no trashes nothing`() = runBlocking {
        val outcome = trash.trash(listOf(item(a))) { false }

        assertEquals(TrashOutcome.NOT_WANTED, outcome)
        assertNotNull(catalog.findByName(a))
        assertNull(entry())
    }

    @Test
    fun `a Drive-only call goes to the trash as a mark, nothing moves`() = runBlocking {
        seed(b, local = false)

        val outcome = trash.trash(listOf(item(b).copy(uri = p.uri("drive/$b"))))

        assertEquals(listOf(b), outcome.trashed)
        assertEquals(LocalPlacement.NONE, entry(b)!!.localPlacement)
        assertNull(catalog.findByName(b))
        assertTrue(p.moves.isEmpty())
    }

    @Test
    fun `F18 a trash waits for a running delete`() = runBlocking {
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delete = async(kotlinx.coroutines.Dispatchers.IO) { RecordingDeleter.withDeleteLock { holding.complete(Unit); release.await() } }
        holding.await()

        val t = async(kotlinx.coroutines.Dispatchers.IO) { trash.trash(listOf(item(a))) }
        delay(300)
        assertFalse("the trash waits for the delete's lock", t.isCompleted)
        assertTrue(p.moves.isEmpty())
        release.complete(Unit)
        delete.await()

        assertEquals(listOf(a), t.await().trashed)
    }

    @Test
    fun `U9 trashCopies takes only the phone copy and leaves the Drive copy in the library`() = runBlocking {
        val outcome = trash.trashCopies(a, listOf(p.uri("dev/$a")), hidesName = false, stillWanted = null)

        assertEquals(listOf(a), outcome.trashed)
        val left = catalog.findByName(a)!!
        assertNull(left.localUri)
        assertEquals(p.uri("drive/$a").toString(), left.driveUri)
        assertFalse(entry()!!.hidesName)
        assertNull("the Drive copy is not the trash's", entry()!!.driveUri)
        assertTrue(p.files.containsKey("$trashDir/$a"))
    }

    // --- restore ---

    @Test
    fun `trash then restore leaves the file, the sidecars, the catalog row and the user's data as they were`() = runBlocking {
        val noteBefore = tdb.noteDao().note(a)
        trash.trash(listOf(item(a)))

        val result = trash.restore(listOf(key)).results[key]

        assertEquals(RestoreResult.Restored(driveCopyGone = false), result)
        assertTrue(listOf(a, "$base.json", "$base.md").all { "dev/$it" in p.files })
        assertTrue(p.files.keys.none { it.startsWith("$trashDir/$base") })
        assertEquals(row(a), catalog.findByName(a))
        assertEquals(noteBefore, tdb.noteDao().note(a))
        assertTrue(tdb.favouriteDao().isFavourite(a))
        assertEquals(listOf("work"), tdb.tagDao().tagsFor(a))
        assertNull(entry())
        assertTrue("the user-data ledger is dirty again (note 7)", a in tdb.userSyncDao().dirtyNames())
        assertNotNull("the .md is marked for a refresh", tdb.textDeleteDao().dirty(a))
    }

    @Test
    fun `U9 restore of a phone copy puts it back on the row that kept the Drive copy`() = runBlocking {
        trash.trashCopies(a, listOf(p.uri("dev/$a")), hidesName = false, stillWanted = null)

        assertEquals(RestoreResult.Restored(), trash.restore(listOf(key)).results[key])

        assertEquals(row(a), catalog.findByName(a))
    }

    @Test
    fun `F10 restore when the name is taken again moves nothing`() = runBlocking {
        trash.trash(listOf(item(a)))
        catalog.upsert(row(a, local = true, drive = false).copy(localUri = p.uri("dev/other.ogg").toString()))

        assertEquals(RestoreResult.NameTaken, trash.restore(listOf(key)).results[key])
        assertTrue(p.files.containsKey("$trashDir/$a"))
        assertEquals(TrashState.IN_TRASH, entry()!!.state)
    }

    @Test
    fun `F6 restore when the Drive copy was removed outside the app says so and restores the phone copy`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.files.remove("drive/$a")

        assertEquals(RestoreResult.Restored(driveCopyGone = true), trash.restore(listOf(key)).results[key])
        val back = catalog.findByName(a)!!
        assertEquals(p.uri("dev/$a").toString(), back.localUri)
        assertNull(back.driveUri)
    }

    @Test
    fun `F9 restore when the old folder can no longer be reached changes nothing`() = runBlocking {
        trash.trash(listOf(item(a)))
        context.contentResolver.releasePersistableUriPermission(p.tree("dev"), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        p.failQuery += "$trashDir/$a"

        assertEquals(RestoreResult.FolderUnreachable, trash.restore(listOf(key)).results[key])
        assertEquals(TrashState.IN_TRASH, entry()!!.state)
        assertNull(catalog.findByName(a))
    }

    @Test
    fun `restore of a name not in the trash says so`() = runBlocking {
        assertEquals(RestoreResult.NotInTrash, trash.restore(listOf(key)).results[key])
    }

    // --- empty ---

    @Test
    fun `empty deletes every copy and sidecar, then runs the cascade exactly once`() = runBlocking {
        trash.trash(listOf(item(a)))
        mockkObject(TranscriptCascade)

        val outcome = trash.deleteForever(listOf(key))

        assertEquals(listOf(key), outcome.emptied)
        assertTrue("every file of the call is gone, in both folders", p.files.keys.none { it.contains(base) })
        coVerify(exactly = 1) { TranscriptCascade.deleteFor(any(), listOf(a), CascadeReason.USER_DELETE) }
        assertNull(tdb.noteDao().note(a))
        assertFalse(tdb.favouriteDao().isFavourite(a))
        assertNull(entry())
    }

    @Test
    fun `empty with a refused Drive delete keeps the data and the entry, and runs no cascade`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.refuseDelete += "drive/$a"
        mockkObject(TranscriptCascade)

        val outcome = trash.deleteForever(listOf(key))

        assertTrue(outcome.emptied.isEmpty())
        assertTrue(key in outcome.kept)
        coVerify(exactly = 0) { TranscriptCascade.deleteFor(any(), listOf(a), any()) }
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
        assertEquals(TrashState.IN_TRASH, entry()!!.state)
        assertTrue(p.files.containsKey("drive/$a"))
    }

    @Test
    fun `F6 a Drive copy changed outside the app is kept and given back to the library, its data with it`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.files["drive/$a"] = TrashTestProvider.Doc(555L, 2_000L)

        val outcome = trash.deleteForever(listOf(key))

        assertEquals(KeptReason.DRIVE_CHANGED, outcome.kept[key])
        assertTrue(p.files.containsKey("drive/$a"))
        assertFalse("the trashed phone copy went", p.files.containsKey("$trashDir/$a"))
        assertEquals(p.uri("drive/$a").toString(), catalog.findByName(a)?.driveUri)
        assertNull(catalog.findByName(a)?.localUri)
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
        assertNull(entry())
    }

    @Test
    fun `a name trashed again while the empty deletes keeps the new trash and the name's data`() = runBlocking {
        trash.trash(listOf(item(a)))
        val again = entry()!!.copy(trashedAt = now + day, state = TrashState.IN_TRASH)
        p.onDelete = { id -> if (id == "drive/$a") runBlocking { store.put(again) } } // the gap: the delete lock is released here
        mockkObject(TranscriptCascade)

        val outcome = trash.deleteForever(listOf(key))

        assertEquals("the exact key planned is the one emptied", listOf(key), outcome.emptied)
        assertNull(store.find(key))
        assertEquals("the new trash's entry is untouched", again, store.find(again.key()))
        coVerify(exactly = 0) { TranscriptCascade.deleteFor(any(), listOf(a), any()) }
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
    }

    @Test
    fun `the empty re-checks its own entry after the delete and stops when it is no longer EMPTYING`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.onDelete = { id -> if (id == "drive/$a") runBlocking { store.setState(key, TrashState.IN_TRASH, now) } }
        mockkObject(TranscriptCascade)

        val outcome = trash.deleteForever(listOf(key))

        assertEquals(KeptReason.BUSY, outcome.kept[key])
        assertEquals(TrashState.IN_TRASH, store.find(key)?.state)
        coVerify(exactly = 0) { TranscriptCascade.deleteFor(any(), listOf(a), any()) }
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
    }

    @Test
    fun `a second trash of a name already in the trash keeps both entries`() = runBlocking {
        journal(TrashState.IN_TRASH, LocalPlacement.NONE)

        trash.trash(listOf(item(a)))

        val all = store.entriesFor(a).filter { it.kind == TrashKind.RECORDING }.map { it.trashedAt }.sorted()
        assertEquals("the new one takes the next free millisecond", listOf(now, now + 1), all)
    }

    @Test
    fun `F8 Drive unreachable at empty keeps everything for the next run`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.failQuery += "drive/$a"

        val outcome = trash.deleteForever(listOf(key))

        assertEquals(KeptReason.UNKNOWN, outcome.kept[key])
        assertTrue(p.deletes.isEmpty())
        assertEquals(TrashState.IN_TRASH, entry()!!.state)
    }

    @Test
    fun `a trashed phone copy that cannot be answered for (SD card removed) is kept`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.failQuery += "$trashDir/$a"

        assertEquals(KeptReason.UNKNOWN, trash.deleteForever(listOf(key)).kept[key])
        assertTrue(p.deletes.isEmpty())
    }

    @Test
    fun `the timed empty is due at the shorter of the entry's keep time and the current one`() = runBlocking {
        trash.trash(listOf(item(a)))
        settings.days = 7

        assertTrue(trash.emptyExpired(now + 6 * day).emptied.isEmpty())
        assertEquals(listOf(key), trash.emptyExpired(now + 7 * day).emptied)
    }

    @Test
    fun `Off empties nothing early, the entry keeps its own keep time`() = runBlocking {
        trash.trash(listOf(item(a)))
        settings.days = TrashSettings.KEEP_OFF

        assertTrue(trash.emptyExpired(now + 29 * day).emptied.isEmpty())
        assertNotNull(entry())
        assertEquals(listOf(key), trash.emptyExpired(now + 30 * day).emptied)
    }

    @Test
    fun `F16 the freeze holds the timed empty, never the user's own tap`() = runBlocking {
        trash.trash(listOf(item(a)))
        context.getSharedPreferences("callvault_prefs", Context.MODE_PRIVATE).edit().putLong("freeze_since", 100L).commit()

        val timed = trash.emptyExpired(now + 60 * day)
        assertEquals(KeptReason.FROZEN, timed.kept[key])
        assertNotNull(entry())
        assertTrue(p.deletes.isEmpty())

        assertEquals(listOf(key), trash.deleteForever(listOf(key)).emptied)
    }

    @Test
    fun `emptyAll takes every entry in the trash`() = runBlocking {
        seed(b)
        trash.trash(listOf(item(a), item(b)))

        assertEquals(2, trash.emptyAll().emptied.size)
        assertTrue(store.all().isEmpty())
    }

    // --- F13 low space ---

    @Test
    fun `F13 low space frees the oldest phone copy first and stops once above the line`() = runBlocking {
        seed(b)
        trash.trash(listOf(item(a)))
        clockNow = now + day
        trash.trash(listOf(item(b)))
        val line = WaitingPolicy.MIN_FREE_BYTES
        trash.freeBytes = { line - 10 + 100L * p.deletes.count { it.endsWith(".ogg") } }

        val outcome = trash.freeSpaceForRecording(0L)

        assertEquals(listOf(key), outcome.emptied)
        assertTrue(outcome.enough)
        assertTrue("the newer one is untouched", p.files.containsKey("$trashDir/$b"))
        assertEquals("one notice, with exactly the bytes freed: audio and two sidecars", listOf(300L), notices)
    }

    @Test
    fun `F13 takes only the phone copy, the Drive copy, the entry and the data stay`() = runBlocking {
        trash.trash(listOf(item(a)))
        trash.freeBytes = { 0L }
        mockkObject(TranscriptCascade)

        trash.freeSpaceForRecording(0L)

        assertFalse(p.files.containsKey("$trashDir/$a"))
        assertTrue("never a Drive copy for space", p.files.containsKey("drive/$a"))
        assertEquals(LocalPlacement.NONE, entry()!!.localPlacement)
        assertEquals(TrashState.IN_TRASH, entry()!!.state)
        coVerify(exactly = 0) { TranscriptCascade.deleteFor(any(), listOf(a), any()) }
        assertEquals("never text for space", "note for $a", tdb.noteDao().note(a)?.text)
    }

    @Test
    fun `F13 takes nothing whose phone copy is on another volume, and says nothing`() = runBlocking {
        trash.trash(listOf(item(a)))
        trash.freeBytes = { 0L }
        trash.onPhoneVolumeUri = { false } // the folder moved: this trash is on the SD card, the phone is what is full

        val outcome = trash.freeSpaceForRecording(0L)

        assertTrue(outcome.emptied.isEmpty())
        assertEquals(0L, outcome.freedBytes)
        assertTrue(p.deletes.isEmpty())
        assertTrue(notices.isEmpty())
    }

    @Test
    fun `F13 does nothing when the phone is above the line`() = runBlocking {
        trash.trash(listOf(item(a)))

        val outcome = trash.freeSpaceForRecording(0L)

        assertTrue(outcome.emptied.isEmpty())
        assertTrue(outcome.enough)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun `F13 does nothing while frozen or when the free space cannot be read`() = runBlocking {
        trash.trash(listOf(item(a)))
        trash.freeBytes = { -1L }
        assertTrue(trash.freeSpaceForRecording(0L).emptied.isEmpty())

        trash.freeBytes = { 0L }
        context.getSharedPreferences("callvault_prefs", Context.MODE_PRIVATE).edit().putLong("freeze_since", 100L).commit()
        assertTrue(trash.freeSpaceForRecording(0L).emptied.isEmpty())
        assertNotNull(entry())
        assertTrue(notices.isEmpty())
    }

    // --- drain ---

    private suspend fun journal(state: TrashState, placement: LocalPlacement, trashUri: Uri? = null) = store.put(
        TrashEntry(
            a, TrashKind.RECORDING, state, hidesName = true, trashedAt = now, keepDays = 30, localPlacement = placement,
            origLocalUri = p.uri("dev/$a").toString(), localParentUri = p.uri("dev").toString(), trashLocalUri = trashUri?.toString(),
            localSize = 100L, localModified = 1_000L, driveUri = p.uri("drive/$a").toString(), driveSize = 100L, driveModified = 1_000L,
            sidecarUris = TrashEntry.joinSidecars(listOf(p.uri("dev/$base.json").toString(), p.uri("dev/$base.md").toString())),
            catalogJson = TrashCatalogRow.encode(row(a)), label = null, appKey = null, durationMs = 61_000L, bytes = 100L, lastTryAt = 0L,
        ),
    )

    @Test
    fun `F1 a process death after the journal, before the move, is finished as a trash`() = runBlocking {
        journal(TrashState.MOVING, LocalPlacement.MARKED)

        assertEquals(1, trash.drain())

        assertEquals(TrashState.IN_TRASH, entry()!!.state)
        assertEquals(LocalPlacement.MOVED, entry()!!.localPlacement)
        assertTrue(p.files.containsKey("$trashDir/$a"))
        assertNull(catalog.findByName(a))
        assertNotNull("never a delete: the data stays", tdb.noteDao().note(a))
    }

    @Test
    fun `F2 a process death after the move, before the database write, finds the file in the trash folder`() = runBlocking {
        journal(TrashState.MOVING, LocalPlacement.MARKED)
        p.dirs += trashDir
        p.files["$trashDir/$a"] = p.files.remove("dev/$a")!!

        trash.drain()

        val e = entry()!!
        assertEquals(TrashState.IN_TRASH, e.state)
        assertEquals(p.uri("$trashDir/$a").toString(), e.trashLocalUri)
        assertNull(catalog.findByName(a))
    }

    @Test
    fun `a half-done trash whose phone copy cannot be answered for stays as it is`() = runBlocking {
        journal(TrashState.MOVING, LocalPlacement.MARKED)
        p.failQuery += "dev/$a"

        trash.drain()

        assertEquals(TrashState.MOVING, entry()!!.state)
        assertNotNull(catalog.findByName(a))
    }

    @Test
    fun `rollback walk an entry whose Drive copy is in the catalog again counts as restored and nothing is deleted`() = runBlocking {
        trash.trash(listOf(item(a)))
        catalog.upsert(row(a, local = false, drive = true))
        mockkObject(TranscriptCascade)

        trash.drain()

        assertNull(entry())
        assertTrue(p.files.containsKey("drive/$a"))
        assertTrue("the phone copy comes back too, onto the row the rollback made", p.files.containsKey("dev/$a"))
        assertEquals(p.uri("dev/$a").toString(), catalog.findByName(a)?.localUri)
        coVerify(exactly = 0) { TranscriptCascade.deleteFor(any(), listOf(a), any()) }
        assertNotNull(tdb.noteDao().note(a))
    }

    @Test
    fun `an interrupted empty is finished as an empty`() = runBlocking {
        trash.trash(listOf(item(a)))
        store.setState(key, TrashState.EMPTYING, now)

        trash.drain()

        assertNull(entry())
        assertTrue(p.files.keys.none { it.contains(base) })
        assertNull(tdb.noteDao().note(a))
    }

    @Test
    fun `an entry this build does not recognise is left alone`() = runBlocking {
        journal(TrashState.UNRECOGNISED, LocalPlacement.MARKED)

        assertEquals(0, trash.drain())
        assertEquals(TrashState.UNRECOGNISED, entry()!!.state)
        assertTrue(p.moves.isEmpty())
    }

    @Test
    fun `a restore interrupted after its journal write is finished by the drain`() = runBlocking {
        trash.trash(listOf(item(a)))
        store.setState(key, TrashState.RESTORING, now)

        assertEquals(1, trash.drain())

        assertNull(store.find(key))
        assertTrue(p.files.containsKey("dev/$a"))
        assertEquals(p.uri("dev/$a").toString(), catalog.findByName(a)?.localUri)
    }

    private suspend fun trashedSummary(state: TrashState): TrashKey {
        // A summary of a call still in the library (part D's M2: a text restore needs its recording, unless it is the item itself).
        catalog.upsert(row(a))
        tdb.summaryDao().upsert(CallSummaryEntry(a, """{"intent":"x","summary":"y"}""", "m", 5L, "x"))
        assertEquals(TextTrash.Written.MOVED, TextTrash.write(tdb, a, Page.Summaries, now, 30, hadAudio = true))
        tdb.summaryDao().deleteFor(a) // the text deleter's own step, after the payload is written
        val k = TrashKey(a, TrashKind.SUMMARY, now)
        if (state != TrashState.IN_TRASH) store.setState(k, state, now)
        p.queries.clear()
        return k
    }

    @Test
    fun `a text restore left RESTORING is finished by the drain, with no file lookup`() = runBlocking {
        val k = trashedSummary(TrashState.RESTORING)

        assertEquals(1, trash.drain())

        assertNull(store.find(k))
        assertNotNull(tdb.summaryDao().summary(a))
        assertTrue("no document lookup, only the orphan sweep's folder listings", p.queries.all { it.endsWith("/children") })
    }

    @Test
    fun `a text empty left EMPTYING is finished by the drain, with no file lookup`() = runBlocking {
        val k = trashedSummary(TrashState.EMPTYING)

        assertEquals(1, trash.drain())

        assertNull(store.find(k))
        assertTrue("no document lookup, only the orphan sweep's folder listings", p.queries.all { it.endsWith("/children") })
        assertTrue(p.deletes.isEmpty())
    }

    @Test
    fun `a text key is emptied through the text trash, never a file lookup, and only when due`() = runBlocking {
        val k = trashedSummary(TrashState.IN_TRASH)
        settings.days = 7

        assertTrue(trash.emptyExpired(now + 6 * day).emptied.isEmpty())
        assertEquals(listOf(k), trash.emptyExpired(now + 7 * day).emptied)
        assertNull(store.find(k))
        assertTrue(p.queries.isEmpty())
        assertTrue(p.deletes.isEmpty())
    }

    // --- review fixes: unknown keeps (H2), batch cost (M1), MOVING (M2), notice (M3), re-dirty (M4), rollback mid-empty (M5) ---

    @Test
    fun `H2a a restore whose move answer is lost finds the file back in its folder and finishes`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.moveThenFail += "$trashDir/$a"

        assertEquals(RestoreResult.Restored(), trash.restore(listOf(key)).results[key])

        assertNull(entry())
        assertEquals(p.uri("dev/$a").toString(), catalog.findByName(a)?.localUri)
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
    }

    @Test
    fun `H2a a restore whose move cannot be placed stays RESTORING, and no empty takes it`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.moveThenFail += "$trashDir/$a"
        p.onMove = { p.failChildren += "dev" } // after the move landed, the parent cannot be listed: where the file is cannot be told
        mockkObject(TranscriptCascade)

        assertEquals(RestoreResult.Unknown, trash.restore(listOf(key)).results[key])
        assertEquals(TrashState.RESTORING, entry()!!.state)

        assertTrue(key in trash.deleteForever(listOf(key)).kept)
        assertTrue(trash.emptyExpired(now + 365 * day).emptied.isEmpty())
        assertTrue(p.files.containsKey("dev/$a"))
        coVerify(exactly = 0) { TranscriptCascade.deleteFor(any(), listOf(a), any()) }

        p.failChildren.clear()
        trash.drain()
        assertNull("the drain finishes the restore", entry())
        assertEquals(p.uri("dev/$a").toString(), catalog.findByName(a)?.localUri)
    }

    @Test
    fun `H2 an empty finds a trashed file back in its folder, keeps everything and finishes the restore`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.files["dev/$a"] = p.files.remove("$trashDir/$a")!! // a restore's move that landed after its answer was lost
        mockkObject(TranscriptCascade)

        assertEquals(KeptReason.UNKNOWN, trash.deleteForever(listOf(key)).kept[key])

        assertEquals(TrashState.RESTORING, entry()!!.state)
        assertTrue(p.files.containsKey("dev/$a"))
        assertTrue(p.files.containsKey("drive/$a"))
        coVerify(exactly = 0) { TranscriptCascade.deleteFor(any(), listOf(a), any()) }
        trash.drain()
        assertNull(entry())
        assertEquals(p.uri("dev/$a").toString(), catalog.findByName(a)?.localUri)
    }

    @Test
    fun `H2 an empty calls a missing copy gone only when both folders list without it`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.files.remove("$trashDir/$a")
        p.failChildren += "dev"
        mockkObject(TranscriptCascade)

        assertEquals(KeptReason.UNKNOWN, trash.deleteForever(listOf(key)).kept[key])
        coVerify(exactly = 0) { TranscriptCascade.deleteFor(any(), listOf(a), any()) }

        p.failChildren.clear()
        assertEquals(listOf(key), trash.deleteForever(listOf(key)).emptied)
    }

    @Test
    fun `H2b a trash whose move answer is lost adopts the file it finds in the trash folder`() = runBlocking {
        p.moveThenFail += "dev/$a"

        trash.trash(listOf(item(a)))

        val e = entry()!!
        assertEquals(TrashState.IN_TRASH, e.state)
        assertEquals(LocalPlacement.MOVED, e.localPlacement)
        assertEquals(p.uri("$trashDir/$a").toString(), e.trashLocalUri)
    }

    @Test
    fun `H2b the drain adopts an untracked file in the trash folder as an entry that hides nothing`() = runBlocking {
        p.dirs += trashDir
        p.files["$trashDir/lost.ogg"] = TrashTestProvider.Doc(50L, 1_000L)

        trash.drain()

        val e = entry("lost.ogg")!!
        assertEquals(TrashState.IN_TRASH, e.state)
        assertFalse(e.hidesName)
        assertEquals(TrashSettings.DEFAULT_KEEP_DAYS, e.keepDays)
        assertEquals(p.uri("$trashDir/lost.ogg").toString(), e.trashLocalUri)
        trash.drain()
        assertEquals("adopted once", 1, store.entriesFor("lost.ogg").size)
    }

    @Test
    fun `M1 a batch trash lists the device folder once, not once per name`() = runBlocking {
        seed(b); seed(c)
        p.queries.clear()

        trash.trash(listOf(item(a), item(b), item(c)))

        assertEquals(1, p.queries.count { it.endsWith("/document/dev/children") })
    }

    @Test
    fun `M1 a batch empty lists the Drive folder at most once`() = runBlocking {
        seed(b); seed(c)
        trash.trash(listOf(item(a), item(b), item(c)))
        p.queries.clear()

        trash.emptyAll()

        assertTrue(p.queries.count { it.endsWith("/document/drive/children") } <= 1)
    }

    @Test
    fun `M2 a second try of a trash whose move did not answer reuses its entry`() = runBlocking {
        journal(TrashState.MOVING, LocalPlacement.MARKED)

        trash.trash(listOf(item(a)))

        assertEquals(1, store.entriesFor(a).count { it.kind == TrashKind.RECORDING })
        assertEquals(TrashState.IN_TRASH, entry()!!.state)
    }

    @Test
    fun `M2 a restore of a MOVING entry puts the call back`() = runBlocking {
        journal(TrashState.MOVING, LocalPlacement.MARKED)

        assertEquals(RestoreResult.Restored(), trash.restore(listOf(key)).results[key])
        assertNull(entry())
        assertEquals(p.uri("dev/$a").toString(), catalog.findByName(a)?.localUri)
    }

    @Test
    fun `M3 the freed figure is kept for the trash screen even without the notification permission`() {
        TrashNotice.seen(context)
        runCatching { TrashNotice.freed(context, 300L, now) }

        assertEquals(TrashNotice.LastFreed(300L, now), TrashNotice.lastFreed(context))
        TrashNotice.seen(context)
        assertNull(TrashNotice.lastFreed(context))
    }

    @Test
    fun `M4 a restore re-dirties the data only after its entry is gone`() = runBlocking {
        trash.trash(listOf(item(a)))
        mockkObject(TrashRedirty)
        var entryAtRedirty: TrashEntry? = entry()
        coEvery { TrashRedirty.run(any(), a, any()) } coAnswers { entryAtRedirty = entry(); callOriginal() }

        trash.restore(listOf(key))

        coVerify(exactly = 1) { TrashRedirty.run(any(), a, any()) }
        assertNull(entryAtRedirty)
    }

    @Test
    fun `M4 the Drive give-back re-dirties the call's data`() = runBlocking {
        trash.trash(listOf(item(a)))
        p.files["drive/$a"] = TrashTestProvider.Doc(999L, 2_000L)
        mockkObject(TrashRedirty)

        trash.deleteForever(listOf(key))

        coVerify(exactly = 1) { TrashRedirty.run(any(), a, any()) }
    }

    @Test
    fun `M5 an empty interrupted after a rollback re-adopted the Drive copy leaves nothing hidden`() = runBlocking {
        trash.trash(listOf(item(a)))
        store.setState(key, TrashState.EMPTYING, now)
        catalog.upsert(row(a, local = false, drive = true))

        trash.drain()

        assertNull(entry())
        assertTrue(p.files.containsKey("drive/$a"))
        assertNotNull(catalog.findByName(a))
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
    }

    private fun trashLines(text: String) = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().lines().filter { text in it }

    @Test
    fun `701 the trash names what was moved, emptied and freed for space by its stamps`() = runBlocking {
        seed(b)
        trash.trash(listOf(item(a)))
        assertTrue("${trashLines("trash done")}", trashLines("trash file: trash done 1").single().endsWith(": stamp=${stampOf(a)}.ogg"))
        trash.freeBytes = { 0L }
        trash.freeSpaceForRecording(0L)
        assertTrue("${trashLines("low space")}", trashLines("trash file: low space emptied 1").single().endsWith(": stamp=${stampOf(a)}.ogg"))
        trash.freeBytes = { 1L shl 40 }
        trash.trash(listOf(item(b)))
        trash.emptyAll()
        val emptied = trashLines("trash file: empty ")
        assertTrue("$emptied", "stamp=${stampOf(b)}" in emptied.last())
    }

    /** The 17 digits a line prints for a recording's date and time. */
    private fun stampOf(name: String) = name.substringBefore('+').filter { it.isDigit() }
}
