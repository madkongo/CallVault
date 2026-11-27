/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend

/**
 * The ONE predicate for "a 2.5.1 original a '(repaired)' copy stands for" (G02-E2, design §5c step 6; review E2-1). Its catalog row
 * stays, so the rescan knows the file; every OTHER consumer of the catalog that acts per name (the library, the transcription
 * queue, the app-call join suggestion, retention and the size cap, the Drive sync, the sync-stalled warning, the transcript
 * sidecar backfill, the forgotten-call offers, the user sidecar) leaves it out through here, never with a copy of its own.
 *
 * A consumer that ACTS (transcribes, deletes, uploads, offers) must treat a failed read as UNKNOWN and do nothing this run
 * ([withoutOrNull] answers null). Only a display may show everything on a failed read ([withoutForDisplay]).
 */
object SupersededOriginals {
    private const val TAG = "CV:Superseded"

    /** The superseded names. Throws when they cannot be read. */
    suspend fun names(context: Context): Set<String> = RecordingDatabase.get(context).repairDao().supersededNames().toSet()

    /** [names], or null when they cannot be read (logged). */
    suspend fun namesOrNull(context: Context): Set<String>? = runCatchingSuspend { names(context) }
        .onFailure { AppLogger.w(TAG, "Could not read the superseded originals: ${it.javaClass.simpleName}") }
        .getOrNull()

    /** [items] without the superseded ones, or null when that cannot be known: an acting consumer then does nothing this run. */
    suspend fun <T> withoutOrNull(context: Context, items: List<T>, nameOf: (T) -> String): List<T>? {
        val superseded = namesOrNull(context) ?: return null
        return if (superseded.isEmpty()) items else items.filterNot { nameOf(it) in superseded }
    }

    /** [items] without the superseded ones; everything on a failed read (display only, as hidden merge parts are). */
    suspend fun <T> withoutForDisplay(context: Context, items: List<T>, nameOf: (T) -> String): List<T> =
        withoutOrNull(context, items, nameOf) ?: items
}
