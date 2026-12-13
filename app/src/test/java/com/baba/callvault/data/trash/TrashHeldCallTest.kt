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
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.LibraryRowActions.Page
import com.baba.callvault.data.transcripts.db.LocalPlacement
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
import com.baba.callvault.data.merge.CallBusy

/**
 * BabApps #582, round 4: a trash batch moves every call that is free and names the ones a merge or un-merge holds; it neither stops at
 * the first held call nor reports all done. Real trash, real deleter, real catalog; a provider with real folders.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrashHeldCallTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val p = TrashTestProvider
    private val catalog get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val a = "20240101_101010.000+0200_in_0501111111.ogg"
    private val b = "20240102_101010.000+0200_in_0502222222.ogg"
    private val c = "20240103_101010.000+0200_in_0503333333.ogg"
    private val trashDir = "dev/${TrashFolder.NAME}"

    private class FakeSettings : TrashSettings {
        override fun keepDays() = 30
        override fun setKeepDays(days: Int) = Unit
        override fun deleteDefault() = DeleteDefault.ASK
        override fun setDeleteDefault(value: DeleteDefault) = Unit
    }

    private lateinit var trash: RecordingTrashImpl

    private fun item(name: String) = RecordingItem(
        uri = p.uri("dev/$name"), displayName = name, sizeBytes = 100L, lastModified = 1_000L, direction = null, displayDate = null,
        startedAtMillis = null, number = null,
    )

    private fun seed(name: String) = runBlocking {
        p.files["dev/$name"] = TrashTestProvider.Doc(100L, 1_000L)
        catalog.upsert(RecordingEntry(name, localUri = p.uri("dev/$name").toString(), localSizeBytes = 100L, lastModified = 1_000L, durationSeconds = 61L, fingerprint = "fp", origin = RecordingOrigin.RECORDED))
    }

    @Before
    fun setUp() {
        p.reset()
        Robolectric.setupContentProvider(TrashTestProvider::class.java, TrashTestProvider.AUTHORITY)
        AppPreferences(context).apply {
            setRecordingFolderUri(p.tree("dev"))
            setDriveFolderUri(p.tree("drive"))
        }
        context.contentResolver.takePersistableUriPermission(p.tree("dev"), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        trash = RecordingTrashImpl(context, RoomTrashStore(tdb), FakeSettings()).also {
            it.freeBytes = { 1L shl 40 }
            it.onPhoneVolume = { true }
            it.onPhoneVolumeUri = { uri -> "/tree/dev/" in uri }
        }
        listOf(a, b, c).forEach(::seed)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        context.contentResolver.persistedUriPermissions.toList().forEach {
            context.contentResolver.releasePersistableUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        catalog.getAll().forEach { catalog.deleteByName(it.displayName) }
        com.baba.callvault.data.merge.TestHolds.reset()
    }

    private fun <T> whileBusy(name: String, block: () -> T): T {
        val claim = com.baba.callvault.data.merge.TestHolds.hold(context, listOf(name))
        try {
            return block()
        } finally {
            com.baba.callvault.data.merge.TestHolds.release(context, claim)
        }
    }

    @Test
    fun `a batch with a held call in the middle moves the others and names the held one`() = runBlocking {
        val outcome = whileBusy(b) { runBlocking { trash.trash(listOf(item(a), item(b), item(c))) } }

        assertEquals("the free calls on both sides of the held one went", listOf(a, c), outcome.trashed)
        assertEquals(listOf(b), outcome.held)
        assertFalse("a held call is not a failure", outcome.failed)
        assertFalse("not reported as all done", outcome.isComplete)
        assertTrue("the held call's file did not move", "dev/$b" in p.files && "$trashDir/$b" !in p.files)
        assertNotNull("and its row is still in the library", catalog.findByName(b))
        assertNull(catalog.findByName(a))
        assertNull(catalog.findByName(c))
    }

    @Test
    fun `a batch whose first call is held still moves the rest`() = runBlocking {
        val outcome = whileBusy(a) { runBlocking { trash.trash(listOf(item(a), item(b))) } }

        assertEquals(listOf(b), outcome.trashed)
        assertEquals(listOf(a), outcome.held)
        assertNotNull(catalog.findByName(a))
    }

    @Test
    fun `a batch of only held calls moves nothing and names them`() = runBlocking {
        val outcome = whileBusy(a) { runBlocking { trash.trash(listOf(item(a))) } }

        assertTrue(outcome.trashed.isEmpty())
        assertEquals(listOf(a), outcome.held)
        assertFalse(outcome.failed)
        assertFalse(outcome.isComplete)
        assertTrue("dev/$a" in p.files)
    }

    @Test
    fun `one copy of a held call is not trashed and the call is named`() = runBlocking {
        val outcome = whileBusy(a) { runBlocking { trash.trashCopies(a, listOf(p.uri("dev/$a")), hidesName = true, stillWanted = null) } }

        assertEquals(listOf(a), outcome.held)
        assertTrue(outcome.trashed.isEmpty())
        assertFalse(outcome.failed)
        assertNotNull(catalog.findByName(a))
    }

    @Test
    fun `the same batch trashes everything once nothing is held`() = runBlocking {
        val outcome = trash.trash(listOf(item(a), item(b)))

        assertEquals(listOf(a, b), outcome.trashed)
        assertTrue(outcome.held.isEmpty())
        assertTrue(outcome.isComplete)
    }

    @Test
    fun heldHiddenChildKeepsNote() = runBlocking<Unit> {
        catalog.deleteByName(a)
        tdb.noteDao().upsertNote(RecordingNoteEntry(a, "held"))
        RecordingDatabase.get(context).mergePartDao().insertAll(listOf(MergePartEntry(b, 1, a, 0, 5, 0, 5, 1, 0, 0)))
        whileBusy(a) {
            runBlocking { RecordingDeleter.withDeleteLock { RecordingCatalog.removeName(context, b, CascadeReason.USER_DELETE) } }
        }
        assertEquals("held", tdb.noteDao().note(a)?.text)
    }
}
