/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.data.recordings.db.PendingUserDeleteEntry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2.5.2 item 7, row 49 (BabApps #528, FIX2-L2): when one copy was refused (the dialog said "kept") and the other could not be
 * reached, the pending-delete record holds only the unreachable copy. The next start never retries the refused one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeleteRefusedNarrowsPendingTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val authority = "delete.scope"
    private val a = "20240101_101010.000+0200_in_0501111111.ogg"

    private fun uri(root: String, name: String) = "content://$authority/tree/$root/document/$root%2F$name".toUri()
    private val pendingDao get() = RecordingDatabase.get(context).pendingUserDeleteDao()

    @Before
    fun setUp(): Unit = runBlocking {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri("content://$authority/tree/drive".toUri())
        }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        pendingDao.clear(pendingDao.names())
        TwoFoldersProvider.files += listOf("dev/$a", "drive/$a")
        dao.upsert(
            RecordingEntry(
                a, localUri = uri("dev", a).toString(), driveUri = uri("drive", a).toString(),
                localSizeBytes = 100L, driveSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED,
            ),
        )
    }

    @After
    fun tearDown(): Unit = runBlocking {
        TranscriptCascade.deleteFor(context, listOf(a), CascadeReason.USER_DELETE)
        pendingDao.clear(listOf(a))
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    private suspend fun pendingUris(): List<String> =
        pendingDao.find(a)?.copyUris.orEmpty().split('\n').filter { it.isNotEmpty() }.map { it.substringBefore('\t') }

    @Test
    fun `refused plus unreachable leaves only the unreachable copy pending, and the restart never touches the refused one`() = runBlocking {
        TwoFoldersProvider.refuse += "dev/$a"
        TwoFoldersProvider.failQuery += "drive/$a"

        val outcome = RecordingDeleter.deleteCopies(context, listOf(uri("dev", a), uri("drive", a)))

        assertEquals(2, outcome.survivors.size)
        assertEquals(listOf(uri("drive", a).toString()), pendingUris())

        // The next start: the provider answers again; the dev copy is still refused and must not even be tried.
        TwoFoldersProvider.failQuery.clear()
        val attempts = mutableListOf<String>()
        TwoFoldersProvider.onDelete = { attempts += it }
        RecordingDeleter.drain(context)

        assertEquals("only the unreachable copy is retried", listOf("drive/$a"), attempts)
        assertTrue("the refused copy is untouched", "dev/$a" in TwoFoldersProvider.files)
        assertEquals("the row keeps the refused device copy", uri("dev", a).toString(), dao.findByName(a)!!.localUri)
    }

    @Test
    fun `a copy that went and one that is unreachable leave only the unreachable one pending`() = runBlocking {
        TwoFoldersProvider.failQuery += "drive/$a"

        RecordingDeleter.deleteCopies(context, listOf(uri("dev", a), uri("drive", a)))

        assertEquals(listOf(uri("drive", a).toString()), pendingUris())
    }

    @Test
    fun `a failure part-way still drops the copy that was refused before it`() = runBlocking {
        TwoFoldersProvider.refuse += "dev/$a"
        mockkObject(RecordingsRepository)
        every { RecordingsRepository.deleteOne(any(), any(), any(), any(), any()) } answers {
            if (secondArg<android.net.Uri>() == uri("drive", a)) throw IllegalStateException("died") else callOriginal()
        }
        try {
            RecordingDeleter.deleteCopies(context, listOf(uri("dev", a), uri("drive", a)))
        } finally {
            unmockkAll()
        }

        assertEquals("the refused copy is not retried; the one the loop never reached stays", listOf(uri("drive", a).toString()), pendingUris())
    }

    @Test
    fun `a gone copy whose catalog clean-up failed stays pending, and the drain finishes the cascade`() = runBlocking {
        TwoFoldersProvider.failQuery += "drive/$a"
        mockkObject(RecordingCatalog)
        coEvery { RecordingCatalog.removeCopyByUri(any(), uri("dev", a), any()) } throws IllegalStateException("db busy")
        try {
            RecordingDeleter.deleteCopies(context, listOf(uri("dev", a), uri("drive", a)))
        } finally {
            unmockkAll()
        }

        assertTrue("the device file is gone", "dev/$a" !in TwoFoldersProvider.files)
        assertTrue("the device line stays: its catalog step never ran", uri("dev", a).toString() in pendingUris())
        assertTrue("the unreachable copy stays too", uri("drive", a).toString() in pendingUris())

        TwoFoldersProvider.failQuery.clear()
        RecordingDeleter.drain(context)

        assertEquals("the drain finished the cascade: no row, no record", null, dao.findByName(a))
        assertEquals(emptyList<String>(), pendingUris())
    }

    @Test
    fun `narrowing is one transaction so parallel narrowings of one record lose no update`() = runBlocking {
        val lines = (1..24).map { "content://x/$it\t10:5" }
        pendingDao.insertAll(listOf(PendingUserDeleteEntry(a, 1L, lines.joinToString("\n"))))

        (1..24).map { n -> async(Dispatchers.IO) { pendingDao.dropSettled(a, setOf("content://x/$n")) } }.awaitAll()

        assertEquals("every narrowing landed", null, pendingDao.find(a))
    }

    @Test
    fun `a line that cannot be read stays, and a whole-recording record is never narrowed`() = runBlocking {
        pendingDao.insertAll(listOf(PendingUserDeleteEntry(a, 1L, "content://x/1\t10:5\nnot-a-line\ncontent://x/2\t10:5")))

        assertTrue(pendingDao.dropSettled(a, setOf("content://x/1", "content://x/2")))
        assertEquals("only the unreadable line is left", "not-a-line", pendingDao.find(a)!!.copyUris)

        pendingDao.insertAll(listOf(PendingUserDeleteEntry(a, 1L, "")))
        assertEquals("a whole-recording record is not touched", false, pendingDao.dropSettled(a, setOf("content://x/1")))
        assertEquals("", pendingDao.find(a)!!.copyUris)
    }
}
