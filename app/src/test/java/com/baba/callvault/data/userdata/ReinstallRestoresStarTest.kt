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
import com.baba.callvault.data.merge.HiddenMergeParts
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-004 (BabApps #431): a reinstall, a data clear or a new phone left an empty database and a folder of calls. Every star and
 * tag was gone, and the next clean-up could delete the calls. The first seeding now reads the user block beside each call
 * and restores them, and rebuilds a merge output's manifest. Through the real seeding step ([seedAndCheck], one batch of CatalogSeedWorker's seed and its sidecar check, G16-B).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReinstallRestoresStarTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private lateinit var io: FakeSidecarFolderIo
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val tdb get() = TranscriptDatabase.get(context)
    private val starred = "20250101_101010.000+0200_in_0501111111.ogg"
    private val tagged = "20250102_101010.000+0200_in_0501111112.ogg"
    private val replaced = "20250103_101010.000+0200_in_0501111113.ogg"
    private val merged = "20250104_101010.000+0200_in_0501111114.ogg"
    private val plain = "20250105_101010.000+0200_in_0501111115.ogg"
    private val all get() = listOf(starred, tagged, replaced, merged, plain)

    private fun json(n: String) = n.substringBeforeLast('.') + ".json"
    private fun entry(n: String, fp: FileFingerprint? = null) =
        RecordingEntry(n, localUri = "$device/document/$n", localSizeBytes = 100L, lastModified = 1_000L, fingerprint = fp?.encode(), origin = RecordingOrigin.RECORDED)

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        io = FakeSidecarFolderIo()
        UserSidecar.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(null)
        RecordingDatabase.get(context).recordingDao().getAll().forEach { RecordingDatabase.get(context).recordingDao().deleteByName(it.displayName) }
        all.forEach { io.put(device, it, "audio") }
        io.put(device, json(starred), UserBlockFormat.write(null, UserBlock(null, true, listOf("work"), 4, 0L)))
        io.put(device, json(tagged), UserBlockFormat.write(null, UserBlock(null, false, listOf("lawyer"), 2, 0L)))
        // The file under this name is NOT the file that was starred (another call's bytes were put there).
        io.put(device, json(replaced), UserBlockFormat.write(null, UserBlock("v1:100:oldbytes", true, emptyList(), 1, 0L)))
        io.put(
            device, json(merged),
            UserBlockFormat.write(
                null,
                UserBlock(
                    null, true, emptyList(), 3, 0L,
                    mergedFrom = listOf(
                        MergedFrom("part-x.ogg", null, 0, 1_000, frameStart = 0, frameCount = 10, encoderDelayUs = 21_333, encoderPaddingUs = 0, originalLastModified = 7),
                        MergedFrom("part-y.ogg", null, 1_000, 2_000, frameStart = 10, frameCount = 20),
                    ),
                ),
            ),
        )
        // This phone's transferred transcripts.db already holds a note of one hidden part.
        tdb.noteDao().upsertNote(RecordingNoteEntry("part-x.ogg", "kept note", 1L))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        (all + "part-x.ogg" + "part-y.ogg").forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        RecordingDatabase.get(context).mergePartDao().deleteParts(merged)
        RecordingDatabase.get(context).recordingDao().getAll().forEach { RecordingDatabase.get(context).recordingDao().deleteByName(it.displayName) }
    }

    private fun seed() = runBlocking {
        seedAndCheck(
            context,
            listOf(entry(starred), entry(tagged), entry(replaced, FileFingerprint(100L, 5L, "newhash")), entry(merged), entry(plain)),
        )
    }

    @Test
    fun `an empty database and a folder with sidecars - the stars and tags come back`() = runBlocking {
        seed()

        assertTrue(tdb.favouriteDao().isFavourite(starred))
        assertEquals(listOf("work"), tdb.tagDao().tagsFor(starred))
        assertEquals(listOf("lawyer"), tdb.tagDao().tagsFor(tagged))
        assertFalse(tdb.favouriteDao().isFavourite(tagged))
        assertFalse("an unmarked call stays unmarked", tdb.favouriteDao().isFavourite(plain))
        assertEquals("no user data on its ledger row (it was only queued, then checked)", 0L, tdb.userSyncDao().find(plain)?.rev ?: 0L)
    }

    @Test
    fun `the ledger takes the sidecar's revision and is clean - nothing is rewritten for no reason`() = runBlocking {
        seed()

        val row = tdb.userSyncDao().find(starred)!!
        assertEquals(4L, row.rev)
        assertFalse(row.isDirty)
    }

    @Test
    fun `a sidecar for other bytes under the same name is not adopted`() = runBlocking {
        seed()

        assertFalse("the star described the old file", tdb.favouriteDao().isFavourite(replaced))
    }

    @Test
    fun `a merge output's manifest is rebuilt from its sidecar, so its parts are hidden again and un-merge still works`() = runBlocking {
        seed()

        val parts = RecordingDatabase.get(context).mergePartDao().partsOf(merged)
        assertEquals(listOf("part-x.ogg", "part-y.ogg"), parts.map { it.partName })
        assertEquals(listOf(0, 10), parts.map { it.frameStart })
        assertEquals(21_333L, parts[0].encoderDelayUs)
        assertEquals(1_000_000L, parts[1].startTimeUs)
        assertTrue("the transferred note of a part is hidden from the lists", "part-x.ogg" in HiddenMergeParts.now(context))
        assertTrue(tdb.favouriteDao().isFavourite(merged))
    }

    /**
     * Changed by G16-B (BabApps #446, design §3.3 T9, r3 N7): rows written before the first list load (a call recorded after a reinstall
     * or a recreate) no longer stop the seed, which used to run only on an empty catalog and so left every other star behind. The seed's
     * insert-ignore keeps the row that was there as it is, and the rest get their user data back.
     */
    @Test
    fun `a row recorded before the seed is kept as it is, and the seed still restores the others`() = runBlocking {
        RecordingCatalog.recordLocal(context, plain, Uri.parse("$device/document/$plain"), 1L, 1L, origin = RecordingOrigin.RECORDED)
        val before = RecordingDatabase.get(context).recordingDao().findByName(plain)

        seed()

        assertEquals("insert-ignore: the recorded row is untouched", before, RecordingDatabase.get(context).recordingDao().findByName(plain))
        assertTrue(tdb.favouriteDao().isFavourite(starred))
    }
}
