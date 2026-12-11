/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.DeviceFolderRescan
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.RenameMatcher
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import java.io.File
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
 * The G10-C carry (G10-B r1 review, a named item) and §11 C's "a rename deletes the old directory": the old name's pass
 * checkpoint goes when the rename is applied (its key holds the old name, so nothing can resume from it). Through the real
 * [DeviceFolderRescan.applyRename], catalog and transcript database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CheckpointRenameTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val from = "cp-old.ogg"
    private val to = "cp-new.ogg"

    @Before
    fun setUp() = runBlocking {
        QueueTestKit.startWorkManager(workManagerRule)
        PassCheckpoint.root(context).deleteRecursively()
        listOf(from, to).forEach { RecordingCatalog.removeName(context, it, CascadeReason.USER_DELETE) }
    }

    @After
    fun tearDown() {
        PassCheckpoint.root(context).deleteRecursively()
        TranscriptionInFlight.releaseAll()
    }

    private fun dirOf(name: String) = File(PassCheckpoint.root(context), PassCheckpoint.sha256(name))

    @Test
    fun `a rename deletes the old name's checkpoint directory and no other`() = runBlocking {
        RecordingCatalog.recordLocal(context, from, "content://dev/$from".toUri(), 900L, 5L, RecordingOrigin.RECORDED)
        PassCheckpoint.open(context, from, "k", 1L)!!.write(PassCheckpoint.Pass(0, 0, 0, emptyList()))
        PassCheckpoint.open(context, "other.ogg", "k", 1L)!!.write(PassCheckpoint.Pass(0, 0, 0, emptyList()))

        val result = DeviceFolderRescan.applyRename(
            context,
            RenameMatcher.Rename(RenameMatcher.Gone(from, "content://dev/$from", 900L, 5L, null), DeviceFolderRescan.Listed(to, "content://dev/$to", 900L, 5L)),
        )

        assertEquals(DeviceFolderRescan.RenameResult.RELINKED, result)
        assertFalse(dirOf(from).exists())
        assertTrue(dirOf("other.ogg").exists())
    }

    @Test
    fun `a rename that is deferred (the file is being transcribed) keeps it`() = runBlocking {
        RecordingCatalog.recordLocal(context, from, "content://dev/$from".toUri(), 900L, 5L, RecordingOrigin.RECORDED)
        PassCheckpoint.open(context, from, "k", 1L)!!.write(PassCheckpoint.Pass(0, 0, 0, emptyList()))
        TranscriptionInFlight.claim(from)

        val result = DeviceFolderRescan.applyRename(
            context,
            RenameMatcher.Rename(RenameMatcher.Gone(from, "content://dev/$from", 900L, 5L, null), DeviceFolderRescan.Listed(to, "content://dev/$to", 900L, 5L)),
        )

        assertEquals(DeviceFolderRescan.RenameResult.DEFERRED, result)
        assertTrue("the running transcription's own checkpoint", dirOf(from).exists())
    }
}
