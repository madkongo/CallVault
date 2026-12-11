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
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.data.userdata.UserBlock
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #426 and #431: the question asked at an unstar and the sweep that follows it agree, now that both read protection
 * from [DurableKeep]. Run through the real [UnstarGuard.Core] on the real environment and the real worker; only the storage
 * folder is an in-memory fake.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnstarRiskMatchesSweepTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val folder = "content://fake.docs/tree/primary%3ARec"
    private lateinit var io: FakeSidecarFolderIo
    private val deleted = mutableListOf<String>()
    private val old = "20240101_101010.000+0200_in_0501111111.ogg"
    private val recent = "${java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)}_101010.000+0200_in_0502222222.ogg"

    @Before
    fun setUp(): Unit = runBlocking {
        io = FakeSidecarFolderIo()
        DurableKeep.ioFactory = { io }
        com.baba.callvault.data.userdata.UserSidecar.ioFactory = { io }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        prefs.setRecordingFolderUri(Uri.parse(folder))
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setFileNameTemplate(AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE)
        prefs.setRetentionDriveDays(0)
        prefs.setRetentionLocalDays(365)
        prefs.setStorageCapBytes(0L)
        listOf(old to 1_000L, recent to System.currentTimeMillis()).forEach { (n, modified) ->
            dao.upsert(RecordingEntry(n, localUri = "$folder/document/$n", localSizeBytes = 500L, lastModified = modified, origin = RecordingOrigin.RECORDED))
            io.put(folder, n, "audio")
            com.baba.callvault.data.transcripts.FavouriteRepository.add(context, n)
            com.baba.callvault.data.userdata.UserSidecar(context).writeFor(n)
        }
        mockkObject(RecordingsRepository)
        mockkObject(RecordingSidecars)
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } answers {
            deleted += secondArg<Uri>().toString().substringAfterLast('/'); true
        }
        coEvery { RecordingSidecars.deleteOrphanedFor(any(), any()) } returns 0
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        DurableKeep.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
        com.baba.callvault.data.userdata.UserSidecar.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        listOf(old, recent).forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        prefs.setRetentionLocalDays(0)
    }

    private fun subject(name: String, modified: Long) = UnstarGuard.Subject(name, name, null, modified)

    private fun sweep() = runBlocking { TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork() }

    @Test
    fun `an old starred call - the unstar question is asked, and the sweep then deletes it`() = runBlocking {
        val core = UnstarGuard.Core(UnstarGuard.AndroidEnv(context))

        val ask = core.toggle(subject(old, 1_000L), currentlyStarred = true)
        assertTrue("the user is asked first", ask != null)
        core.confirmUnstar(ask!!)
        sweep()

        assertEquals("what the question warned about is what happens", listOf(old), deleted)
        assertNull("the unstar wrote its sidecar, so the old file protects nothing", io.text(folder, old.substringBeforeLast('.') + ".json"))
    }

    @Test
    fun `a recent starred call - no question, and the sweep keeps it after the unstar`() = runBlocking {
        val core = UnstarGuard.Core(UnstarGuard.AndroidEnv(context))

        val ask = core.toggle(subject(recent, System.currentTimeMillis()), currentlyStarred = true)
        sweep()

        assertNull("nothing to ask: it is not due", ask)
        assertEquals(emptyList<String>(), deleted)
    }

    @Test
    fun `a call starred only in its sidecar is kept by the sweep`() = runBlocking {
        // The database lost the star (a reinstall) but the file beside the call still says starred.
        io.put(folder, old.substringBeforeLast('.') + ".json", UserBlockFormat.write(null, UserBlock(null, true, emptyList(), 1, 0L)))
        val tdb = com.baba.callvault.data.transcripts.db.TranscriptDatabase.get(context)
        tdb.favouriteDao().deleteFor(old)
        tdb.userSyncDao().deleteFor(old)

        sweep()

        assertEquals("the sidecar protects it", emptyList<String>(), deleted)
    }
}
