/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import com.baba.callvault.data.UserWrites
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem

/**
 * The Home screen's user-data writes, on [UserWrites] instead of the composition's scope (G11-A, CH12): recreation
 * cancels `rememberCoroutineScope()`, and with it a note, tag or text delete launched from the screen. HomeScreen only
 * calls out to these. Text deletes are [com.baba.callvault.data.transcripts.LibraryTextDeleter]'s (G11-A2).
 */
internal object HomeUserWrites {

    /** The document keys of the copies a page shows, recorded with each note or tag write (R2-M3). Empty without a row. */
    fun copyKeysOf(item: RecordingItem?): Set<String> =
        if (item == null) emptySet() else listOfNotNull(item.uri, item.localUri, item.driveUri).map(RecordingDeleter::keyOf).toSet()

    /** The note save for a page showing [displayName] (and [item], when the page has a recording row). Never suspends. */
    fun noteSaver(context: Context, displayName: String, item: RecordingItem?): (String) -> Unit {
        val app = context.applicationContext
        val keys = copyKeysOf(item)
        return { text -> UserWrites.note(app, displayName, text, keys) }
    }

    /** A tag or mark write about [displayName] (null: about no single recording, a tag renamed everywhere), in the FIFO. */
    fun tagWrite(context: Context, displayName: String?, item: RecordingItem?, block: suspend (Context) -> Unit) {
        val app = context.applicationContext
        UserWrites.write(app, UserWrites.Kind.TAGS, displayName, copyKeysOf(item)) { block(app) }
    }
}
