/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * The one-time notice that transcription waits for a speech model (BabApps #576).
 *
 * "After each call" with no model and no cloud engine used to retry in a loop and say nothing. Now each such run is held
 * ([TranscriptionHolds.holdForMissingModel]) and the user is told ONCE, until a model arrives: told again only after
 * [clear], which the release does when the model is there. The told mark is written AFTER the notice was posted, so a failed
 * post is tried again by the next held call, not forgotten. Its own preferences file; reads and commits are off the main thread.
 */
internal object ModelWaitingNotice {

    const val FILE = "cv_transcription_model_notice"
    private const val KEY_TOLD = "told"

    /** Test seam: the notice's preferences (a test makes `commit()` fail, as a full disk does). */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var prefsFor: (Context) -> android.content.SharedPreferences = { context ->
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    private fun prefs(context: Context) = prefsFor(context)

    /**
     * Set when a [clear] could not be committed (BabApps #576 L4): the stored mark may still say "told", so this process ignores it and
     * tells the next missing model anyway. Cleared by a later commit that succeeds.
     */
    @Volatile
    private var clearRefused = false

    /**
     * Posts the notice unless it was already told since the last [clear]. Returns whether it posted. The told mark is written only
     * after a REAL post: no notification permission, or a failed notify, leaves it unwritten (with an always-on line), and the next
     * held call or app start tries again, which is also what shows it once the permission is granted.
     */
    @Synchronized
    fun tellOnce(context: Context): Boolean {
        val app = context.applicationContext
        if (!clearRefused && prefs(app).getBoolean(KEY_TOLD, false)) return false
        if (!TranscriptNotifier.modelNeeded(app)) {
            CallEndLog.record(app, SafeLine.of(LibraryLines.TRANSCRIPTION_MODEL_NOTICE_SKIPPED))
            return false
        }
        if (prefs(app).edit().putBoolean(KEY_TOLD, true).commit()) clearRefused = false else tellNotKept(app)
        return true
    }

    /** A model (or an engine) is there: takes the notice down and lets the next missing model be told again. */
    fun clear(context: Context) {
        val app = context.applicationContext
        if (prefs(app).edit().remove(KEY_TOLD).commit()) {
            clearRefused = false
        } else {
            clearRefused = true
            tellNotKept(app)
        }
        TranscriptNotifier.clearModelNeeded(app)
    }

    /** The app start with a model present (BabApps #576 L4): a stale told mark (an earlier clear was refused) is cleared again. */
    fun clearStaleMark(context: Context) {
        if (prefs(context.applicationContext).getBoolean(KEY_TOLD, false)) clear(context)
    }

    private fun tellNotKept(app: Context) {
        CallEndLog.record(app, SafeLine.of(MiscLines.TRANSCRIPTION_MODEL_NOTICE_MARK_NOT_KEPT, Arg.failure(IllegalStateException("commit refused"))))
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        clearRefused = false
        prefsFor = { context -> context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE) }
    }
}
