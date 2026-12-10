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
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #539 review M1: an upload that lands for a trashed name is added to the one entry its phone copy belongs to, never by name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrashStampGateTest {
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261101_100000.000+0200_out_123.ogg"
    private val older = Uri.parse("content://test/tree/r/document/older%2F$name")
    private val newer = Uri.parse("content://test/tree/r/document/newer%2F$name")
    private val landed = Uri.parse("content://com.google.android.apps.docs.storage/tree/d/document/landed")
    private val trashDao get() = TranscriptDatabase.get(context).trashDao()

    private fun entry(at: Long, source: Uri, state: TrashState = TrashState.IN_TRASH) = TrashEntry(
        displayName = name, kind = TrashKind.RECORDING, state = state, hidesName = true, trashedAt = at, keepDays = 30,
        localPlacement = LocalPlacement.MARKED, origLocalUri = source.toString(), localParentUri = null, trashLocalUri = null,
        localSize = 500L, localModified = 1L, driveUri = null, driveSize = null, driveModified = null, sidecarUris = "",
        catalogJson = null, label = null, appKey = null, durationMs = null, bytes = 500L, lastTryAt = 0L,
    )

    private suspend fun stamp(source: Uri?): TrashStampGate.Verdict =
        TrashStampGate.stampUnlessTrashed(context, TrashStampGate.Reader.COPY, name, landed, 500L, 7L, source) { error("a trashed call was stamped") }

    @Test
    fun `the landed upload goes to the entry of its own phone copy, not the newest entry of the name`() = runBlocking {
        trashDao.put(entry(1L, older))
        trashDao.put(entry(2L, newer))

        assertEquals(TrashStampGate.Verdict.TRASHED, stamp(older))

        assertEquals(landed.toString(), trashDao.find(name, TrashKind.RECORDING, 1L)!!.driveUri)
        assertNull("the newer entry of the name took an upload that is not its own", trashDao.find(name, TrashKind.RECORDING, 2L)!!.driveUri)
    }

    @Test
    fun `the landed upload of the newer call goes to the newer entry only`() = runBlocking {
        trashDao.put(entry(1L, older))
        trashDao.put(entry(2L, newer))

        stamp(newer)

        assertNull("the older entry of the name took an upload that is not its own", trashDao.find(name, TrashKind.RECORDING, 1L)!!.driveUri)
        assertEquals(landed.toString(), trashDao.find(name, TrashKind.RECORDING, 2L)!!.driveUri)
    }

    @Test
    fun `an entry not settled in the trash is never written, so a step part A took is not undone`() = runBlocking {
        trashDao.put(entry(1L, older, TrashState.RESTORING))

        stamp(older)

        val after = trashDao.find(name, TrashKind.RECORDING, 1L)!!
        assertEquals(TrashState.RESTORING, after.state)
        assertNull(after.driveUri)
    }

    @Test
    fun `an upload whose phone copy matches no entry is left untracked`() = runBlocking {
        trashDao.put(entry(1L, older))

        assertEquals(TrashStampGate.Verdict.TRASHED, stamp(null))

        assertNull(trashDao.find(name, TrashKind.RECORDING, 1L)!!.driveUri)
    }
}
