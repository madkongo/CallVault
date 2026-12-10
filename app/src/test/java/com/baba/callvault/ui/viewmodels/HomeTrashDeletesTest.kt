/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import androidx.core.net.toUri
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.TrashDeleteRouter
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.data.trash.TrashOutcome
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.testing.IsolatedDbRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #539 review M3 and M4: what the library's Retry does with a survivor, and what its Undo restores. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeTrashDeletesTest {
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val name = "20261201_100000.000+0200_out_123.ogg"
    private val drive = "content://drive/document/$name".toUri()
    private val first = TrashKey(name, TrashKind.RECORDING, 1_000L)
    private val second = TrashKey(name, TrashKind.RECORDING, 2_000L)

    @Test
    fun `a survivor with no remembered choice is retried into the trash, never deleted (M3)`() {
        val deletes = HomeTrashDeletes()
        assertEquals(listOf(drive) to emptyList<android.net.Uri>(), deletes.takeRetry(listOf(drive), DeleteChoice.TRASH))
    }

    @Test
    fun `a remembered permanent choice still deletes on retry`() {
        val deletes = HomeTrashDeletes()
        deletes.outcomeOf(TrashDeleteRouter.Routed.Deleted(RecordingDeleter.DeleteOutcome(false, listOf(RecordingDeleter.CopyPlace(RecordingDeleter.CopyKind.DRIVE, drive)))))
        assertEquals(emptyList<android.net.Uri>() to listOf(drive), deletes.takeRetry(listOf(drive), DeleteChoice.TRASH))
    }

    @Test
    fun `Undo after a retry restores every entry both attempts created (M4)`() {
        val deletes = HomeTrashDeletes()
        val partial = TrashOutcome(emptyList(), emptyList(), listOf(RecordingDeleter.CopyPlace(RecordingDeleter.CopyKind.DRIVE, drive, unknown = true)), false)
        deletes.outcomeOf(TrashDeleteRouter.Routed.Trashed(partial, listOf(first)))
        deletes.outcomeOf(TrashDeleteRouter.Routed.Trashed(TrashOutcome(listOf(name), emptyList(), emptyList(), false), listOf(second)), isRetry = true)

        assertEquals(listOf(first, second) to 0, deletes.undoKeysFor(listOf(name)))
        assertEquals(listOf(name), deletes.snack.value?.names)
    }

    @Test
    fun `a new tap replaces the previous Undo`() {
        val deletes = HomeTrashDeletes()
        deletes.outcomeOf(TrashDeleteRouter.Routed.Trashed(TrashOutcome(listOf(name), emptyList(), emptyList(), false), listOf(first)))
        deletes.outcomeOf(TrashDeleteRouter.Routed.Trashed(TrashOutcome(listOf(name), emptyList(), emptyList(), false), listOf(second)))
        assertEquals(listOf(second) to 0, deletes.undoKeysFor(listOf(name)))
    }
}
