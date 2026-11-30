/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.data.voip

import android.content.Context
import com.baba.callvault.utils.DurablePrefs

/**
 * Whether a calling app's notice is a PROVEN answer signal (G03-C, design W2-G03 §4.4, #178, M11.1, M11.7).
 *
 * A hold on an unproven signal can lose an answered call; recording the ring loses nothing. So a normal-mode call is held for
 * "Start when they answer" only when its package is [proven] here. It is set once an earlier call of that package showed
 * RINGING and then ANSWERED in the host's answer state while the call was NOT held (the answer loop keeps polling such a call
 * for learning only). Persisted per package, because the signal is a property of the app's notification: learning per call
 * would always arrive too late for that call. Never set by a guess, never by a held call. Pruned with the other per-app sets.
 */
@DurablePrefs(offMain = "the answer loop (Dispatchers.IO) learns; the coordinator's start reads (a prefs read, never a commit)")
object VoipAnswerSignal {

    private const val PREFS = "voip_answer_signal"
    private const val KEY_PROVEN = "proven"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun proven(context: Context, pkg: String): Boolean = pkg in provenSet(context)

    fun provenSet(context: Context): Set<String> = prefs(context).getStringSet(KEY_PROVEN, emptySet()).orEmpty().toSet()

    /** [pkg] showed RINGING then ANSWERED unheld. True when it is now proven (a write that failed answers false: it is learned next time). */
    @Synchronized
    fun learn(context: Context, pkg: String): Boolean {
        val p = prefs(context)
        val now = p.getStringSet(KEY_PROVEN, emptySet()).orEmpty()
        if (pkg in now) return true
        return p.edit().putStringSet(KEY_PROVEN, now + pkg).commit()
    }

    /** Drops every package that is no longer installed: a reinstall starts unproven (M11.6). */
    @Synchronized
    fun prune(context: Context, installed: (String) -> Boolean): Boolean {
        val p = prefs(context)
        return p.edit().putStringSet(KEY_PROVEN, p.getStringSet(KEY_PROVEN, emptySet()).orEmpty().filter(installed).toSet()).commit()
    }

    /** Test hook. */
    @Synchronized
    fun clearForTest(context: Context) { prefs(context).edit().clear().commit() }
}
