/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Each recording's own [PlaybackLevel] (BabApps #689), by display name; a recording at normal has no key. Kept on this phone
 * only: not in the sidecar, not synced, not carried by a merge (a lost level costs one slider move, never a recording).
 * The key goes when the recording is deleted for good ([com.baba.callvault.data.transcripts.TranscriptCascade]) and follows
 * a rename ([com.baba.callvault.data.transcripts.TranscriptRekey]).
 */
object PlaybackLevels {

    private const val TAG = "CV:PlaybackLevels"
    private const val FILE = "cv_playback_levels"

    /** Moves on every change, so a page showing a level reads it again. */
    private val revision = MutableStateFlow(0)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The level saved for [name]; normal when there is none, when [name] is null, or when it cannot be read (one line, the bad key removed). */
    fun get(context: Context, name: String?): PlaybackLevel {
        if (name == null) return PlaybackLevel.NORMAL
        return try {
            val raw = prefs(context).getString(name, null) ?: return PlaybackLevel.NORMAL
            PlaybackLevel.decode(raw) ?: run {
                prefs(context).edit().remove(name).apply()
                unreadable(context, IllegalArgumentException())
                PlaybackLevel.NORMAL
            }
        } catch (e: RuntimeException) {
            // A value of another type (ClassCastException) or a prefs failure: play at normal volume and say so.
            unreadable(context, e)
            PlaybackLevel.NORMAL
        }
    }

    private fun unreadable(context: Context, e: Throwable) {
        CallEndLog.record(context, SafeLine.of(UiLines.PLAYBACK_LEVEL_UNREADABLE, Arg.cls(e)))
    }

    /** Saves [level] for [name] (normal removes the key). In memory at once, on disk soon after (apply). */
    fun set(context: Context, name: String, level: PlaybackLevel) {
        val edit = prefs(context).edit()
        if (level.isNormal) edit.remove(name) else edit.putString(name, PlaybackLevel.encode(level))
        edit.apply()
        revision.update { it + 1 }
    }

    /** The level of [name] as it changes, for the recording's page. Read off the main thread. */
    fun observe(context: Context, name: String): Flow<PlaybackLevel> =
        revision.map { get(context, name) }.flowOn(Dispatchers.IO)

    /** Drops the levels of recordings deleted for good. Off the main thread (it commits). */
    fun clear(context: Context, names: Collection<String>) {
        val p = prefs(context)
        if (names.none(p::contains)) return
        val edit = p.edit()
        names.forEach(edit::remove)
        if (!edit.commit()) AppLogger.w(TAG, "Could not clear the playback levels of ${names.size} deleted recording(s)")
        revision.update { it + 1 }
    }

    /** Moves [from]'s level to [to] when a recording's data moved to a new name. Off the main thread (it commits). */
    fun rename(context: Context, from: String, to: String) {
        if (from == to) return
        val p = prefs(context)
        // A value of another type is not moved: the new name starts at normal (and the old key goes with the old name's delete).
        val raw = runCatching { p.getString(from, null) }
            .onFailure { AppLogger.w(TAG, "A renamed recording's playback level could not be read (${it.javaClass.simpleName}); not moved") }
            .getOrNull() ?: return
        if (!p.edit().remove(from).putString(to, raw).commit()) AppLogger.w(TAG, "Could not move a renamed recording's playback level")
        revision.update { it + 1 }
    }

    internal fun clearForTest(context: Context) {
        prefs(context).edit().clear().commit()
    }
}
