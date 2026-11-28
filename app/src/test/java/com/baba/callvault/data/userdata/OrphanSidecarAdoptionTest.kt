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
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #247 (BabApps #431), rule 5: a starred call renamed outside the app that the catalog never paired (no fingerprint) still
 * keeps its star. The orphan sidecar (no audio of its name) is matched to the new file by size, then content key.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OrphanSidecarAdoptionTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private lateinit var io: FakeSidecarFolderIo
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val tdb get() = TranscriptDatabase.get(context)
    private val print = FileFingerprint(size = 4096L, modifiedMs = 1L, hash = "cafe")
    private val renamed = "renamed-by-hand.ogg"
    private val other = "someone-elses.ogg"

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        io = FakeSidecarFolderIo()
        UserSidecar.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(null)
        io.put(device, renamed, "audio"); io.put(device, other, "audio")
        // the sidecar of the old name, whose audio is gone
        io.put(device, "old-name.json", UserBlockFormat.write(null, UserBlock(print.contentKey(), true, listOf("work"), 6, 0L)))
        RecordingCatalog.recordLocal(context, renamed, Uri.parse("$device/document/$renamed"), 4096L, 1L, origin = RecordingOrigin.RECORDED)
        RecordingCatalog.recordLocal(context, other, Uri.parse("$device/document/$other"), 4096L, 1L, origin = RecordingOrigin.RECORDED)
        val dao = RecordingDatabase.get(context).recordingDao()
        dao.upsert(dao.findByName(renamed)!!.copy(fingerprint = print.encode()))
        dao.upsert(dao.findByName(other)!!.copy(fingerprint = FileFingerprint(4096L, 1L, "different").encode()))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        listOf(renamed, other).forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE); RecordingCatalog.removeName(context, it, CascadeReason.USER_DELETE) }
    }

    @Test
    fun `the file with the starred call's content key gets the star and tags, and the sidecar follows its name`() = runBlocking {
        UserDataReconciler.reconcile(context, listOf(renamed))

        assertTrue(tdb.favouriteDao().isFavourite(renamed))
        assertEquals(listOf("work"), tdb.tagDao().tagsFor(renamed))
        assertNull("the orphan is now the file's own sidecar", io.text(device, "old-name.json"))
        assertTrue((UserBlockFormat.read(io.text(device, "renamed-by-hand.json")) as UserRead.Present).block.starred)
    }

    @Test
    fun `a file of the same size but other bytes gets nothing`() = runBlocking {
        UserDataReconciler.reconcile(context, listOf(other))

        assertFalse(tdb.favouriteDao().isFavourite(other))
        assertTrue("the orphan waits for its own file", io.text(device, "old-name.json") != null)
    }

    @Test
    fun `the content key is the size and the bytes' hash, not the time, so a copy to a new phone matches`() {
        val copy = FileFingerprint(size = 4096L, modifiedMs = 99_999L, hash = "cafe")

        assertEquals(print.contentKey(), copy.contentKey())
        assertFalse("the rescan's own pairing still looks at the time", FileFingerprint.isSameFile(print, copy))
    }
}
