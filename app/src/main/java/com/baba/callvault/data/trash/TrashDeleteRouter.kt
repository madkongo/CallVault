/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem

/**
 * PART B owns this file. The one hook every whole-recording user delete (U1, U2, U3, U6, U8, U9) goes through: it applies the
 * dialog's answer and the "When I delete" setting, then calls either [RecordingTrash] or today's [RecordingDeleter]. U4, U5, U7
 * and U10 (single-copy and repair deletes) stay permanent and never come here.
 */
object TrashDeleteRouter {

    /** What a routed delete did. The screen shows [Deleted] exactly as today, and [Trashed] as "Moved to trash · Undo". */
    sealed interface Routed {
        data class Deleted(val outcome: RecordingDeleter.DeleteOutcome) : Routed
        data class Trashed(val outcome: TrashOutcome) : Routed
    }

    /**
     * The choice a delete runs with. Trash off: always PERMANENT. "Always trash"/"Always delete": that, whatever [dialogChoice].
     * "Ask each time": [dialogChoice], which must then be non-null (null throws IllegalArgumentException: a UI bug, never a guess).
     */
    fun choiceFor(dialogChoice: DeleteChoice?, settings: TrashSettings): DeleteChoice =
        throw NotImplementedError("#539 part B: TrashDeleteRouter.choiceFor")

    /** Whether the delete dialog must ask (trash on AND "Ask each time"). Part C's dialog reads this to pick its layout. */
    fun mustAsk(settings: TrashSettings): Boolean =
        throw NotImplementedError("#539 part B: TrashDeleteRouter.mustAsk")

    /** U1, U2, U3: whole recordings by name. */
    suspend fun deleteWhole(context: Context, items: List<RecordingItem>, choice: DeleteChoice, stillWanted: (() -> Boolean)? = null): Routed =
        throw NotImplementedError("#539 part B: TrashDeleteRouter.deleteWhole")

    /** U6: retry of the survivors, with the same choice the first tap made. */
    suspend fun retry(context: Context, survivors: List<Uri>, choice: DeleteChoice): Routed =
        throw NotImplementedError("#539 part B: TrashDeleteRouter.retry")

    /** U8: the after-call Delete answer. ASK and TRASH settings trash; PERMANENT deletes as today. True when something went. */
    suspend fun afterCallExplicit(context: Context, item: RecordingItem, stillWanted: () -> Boolean): Boolean =
        throw NotImplementedError("#539 part B: TrashDeleteRouter.afterCallExplicit")

    /**
     * U9: the after-call timeout. Only [uris] (the phone copy, plus the Drive copies AfterCallTimeoutDrive proved ours), never by
     * name. [hidesName] false when a copy the timeout may not touch stays in the library. Trash on: [RecordingTrash.trashCopies];
     * trash off: today's per-URI deletes.
     */
    suspend fun afterCallTimeout(context: Context, displayName: String, uris: List<Uri>, hidesName: Boolean, stillWanted: () -> Boolean): Routed =
        throw NotImplementedError("#539 part B: TrashDeleteRouter.afterCallTimeout")
}
