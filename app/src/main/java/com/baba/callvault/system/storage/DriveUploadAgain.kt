/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * "Upload again" (G16 §4.4, r3 N1): the user asks CallVault to upload the calls it stopped uploading because their Drive copies were
 * deleted in Drive. The tap is pinned to the snapshot the row showed (checklist 9): only rows marked at or before [Snapshot.at] are
 * cleared, so a call marked after the row was drawn is not swept along. Then the catch-up (Immediate) or a sweep (Daily/Weekly) runs.
 */
object DriveUploadAgain {

    /** What the Settings row shows: how many calls are marked, read at [at]. */
    data class Snapshot(val count: Int, val at: Long)

    /** Off the main thread. Null when the catalog cannot be read (the row is then not shown: no count, no claim). */
    suspend fun snapshot(context: Context, now: Long = System.currentTimeMillis()): Snapshot? =
        runCatchingSuspend { Snapshot(RecordingDatabase.get(context).recordingDao().markedDeletedCount(), now) }.getOrNull()

    /** Clears the marks of [snapshot]'s rows and re-queues them. Returns how many were cleared, or null when the write failed. */
    suspend fun run(context: Context, snapshot: Snapshot): Int? {
        val cleared = runCatchingSuspend { RecordingDatabase.get(context).recordingDao().clearMarkedDeletedUpTo(snapshot.at) }.getOrNull()
            ?: return null.also { UsbDebuggingEvents.record(context, SafeLine.of(DriveLines.UPLOAD_AGAIN_NOT_CLEARED)) }
        UsbDebuggingEvents.record(context, SafeLine.of(DriveLines.UPLOAD_AGAIN_CLEARED, Arg.count(cleared)))
        if (cleared == 0) return 0
        // Immediate: the catch-up re-queues them now. Daily/Weekly: the next scheduled sweep uploads them (its marks are gone). A second,
        // one-off sweep is NOT started beside the periodic one: two sweeps at once would share DriveCopyStop and could upload one file
        // twice (a deviation from the design's "enqueues a sweep", stated in the report).
        if (AppPreferences(context).getSyncScheduleMode() == SyncScheduleMode.IMMEDIATE) DriveCatchUpWorker.runNow(context, minAgeMs = 0L, ignoreBackoff = true)
        return cleared
    }
}
