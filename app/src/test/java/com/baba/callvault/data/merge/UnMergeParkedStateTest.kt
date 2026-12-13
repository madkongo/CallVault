/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.recordings.TwoFoldersProvider
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.ui.common.UnMergeParked
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #582, round 4: the words of a parked un-merge match what is really left. An attempt can remove the joined recording's file and
 * then end without removing its row, so "nothing was deleted" would be false; the state is read from the catalogue and the folder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnMergeParkedStateTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authority = "parked.state"
    private val merged = "20260901_143200.001+0300_out_5551234.m4a"
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val parts get() = RecordingDatabase.get(context).mergePartDao()

    private fun uri(name: String): Uri = "content://$authority/tree/dev/document/dev%2F$name".toUri()

    @Before
    fun setUp(): Unit = runBlocking {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        parts.insertAll(listOf(MergePartEntry(merged, 1, "p1.m4a", 0, 10, 0L, 1_000_000L, 1L, 0L, 0L)))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        parts.deleteParts(merged)
        dao.deleteByName(merged)
        TwoFoldersProvider.reset()
    }

    private fun row() = RecordingEntry(merged, localUri = uri(merged).toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.MERGED)

    @Test
    fun `the joined recording still on the phone is kept`() = runBlocking {
        TwoFoldersProvider.files += "dev/$merged"
        dao.upsert(row())

        assertEquals(UnMergeParked.State.JOINED_KEPT, UnMergeParked.stateOf(context, merged))
    }

    @Test
    fun `a row whose file an attempt already removed says the file is gone, and does not say nothing was deleted`() = runBlocking {
        dao.upsert(row()) // the row stays, the file is not in the folder

        val state = UnMergeParked.stateOf(context, merged)!!
        val words = UnMergeParked.text(context, UnMergeParked.Item(merged, "the call", state))

        assertEquals(UnMergeParked.State.FILE_GONE, state)
        assertEquals(context.getString(R.string.unmerge_resume_stuck_file_gone, "the call"), words)
        assertFalse(words.contains("nothing was deleted", ignoreCase = true) || words.contains("joined recording are kept"))
    }

    @Test
    fun `a merged call whose row is gone is a clean-up, and one with nothing left is stale`() = runBlocking {
        assertEquals(UnMergeParked.State.ROW_GONE, UnMergeParked.stateOf(context, merged))

        parts.deleteParts(merged)

        assertNull("no manifest and no row: nothing left to finish", UnMergeParked.stateOf(context, merged))
    }
}
