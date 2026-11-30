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
 * Whether this phone lets CallVault see which app owns an app call's capture (G03-A, BabApps #433 §2.6, M4).
 *
 * The recorder sees the uids in the recording configurations only with MODIFY_AUDIO_ROUTING; E0 measured it absent for
 * the shell on SDK 30 and 31, and an OEM build can differ either way. Decided from the live reads, never from SDK_INT: when
 * [THRESHOLD] app calls in a row read the capture owner as unreadable, an app switched off cannot be skipped on this phone,
 * and the user who switched one off is told once (a Home row). The first readable call resets the streak. Nothing is ever
 * skipped because of this; it only explains why a switched-off app was recorded. Device-local, never exported (G09,
 * appendix B: `voip_identity_readability`).
 */
@DurablePrefs(offMain = "the start worker (note) and the Home card's viewModelScope IO launch (state, dismiss)")
object IdentityReadability {

    const val PREFS = "voip_identity_readability"
    const val THRESHOLD = 3

    /** [justCrossed]: this call made the streak reach [THRESHOLD] (the always-on line is written once, then). */
    data class Note(val streak: Int, val justCrossed: Boolean)

    private const val KEY_STREAK = "streak"
    private const val KEY_DISMISSED = "dismissed"

    /** The unread streak now, for the report's settings block (#442); 0 when none. */
    fun streak(context: Context): Int = prefs(context).getInt(KEY_STREAK, 0)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** One app call's first identity read. A failed write keeps the old streak (the row may come one call late, never wrongly). */
    @Synchronized
    fun note(context: Context, capUnread: Boolean): Note {
        val p = prefs(context)
        val before = p.getInt(KEY_STREAK, 0)
        if (!capUnread) {
            if (before != 0 || p.getBoolean(KEY_DISMISSED, false) || p.getStringSet(KEY_PKG_STREAKS, emptySet()).orEmpty().isNotEmpty()) {
                p.edit().putInt(KEY_STREAK, 0).putStringSet(KEY_PKG_STREAKS, emptySet()).putBoolean(KEY_DISMISSED, false).commit()
            }
            return Note(0, false)
        }
        val streak = before + 1
        val written = p.edit().putInt(KEY_STREAK, streak).commit()
        return Note(if (written) streak else before, written && streak == THRESHOLD)
    }

    /**
     * A call where [pkg] (switched off) owned the call-voice capture and playback but an unreadable mode blocked its skip
     * (A1-2): the user's switch did nothing for it. [THRESHOLD] such calls in a row for one package show the same Home row.
     * [blocked] false is a readable call of it: every streak resets.
     */
    @Synchronized
    fun notePackage(context: Context, pkg: String, blocked: Boolean): Note {
        val p = prefs(context)
        if (!blocked) {
            p.edit().putInt(KEY_STREAK, 0).putStringSet(KEY_PKG_STREAKS, emptySet()).putBoolean(KEY_DISMISSED, false).commit()
            return Note(0, false)
        }
        val streaks = decode(p.getStringSet(KEY_PKG_STREAKS, emptySet()).orEmpty())
        val n = (streaks[pkg] ?: 0) + 1
        val written = p.edit().putStringSet(KEY_PKG_STREAKS, encode(streaks + (pkg to n))).commit()
        return Note(if (written) n else n - 1, written && n == THRESHOLD)
    }

    private const val KEY_PKG_STREAKS = "pkg_streaks"
    private fun encode(m: Map<String, Int>): Set<String> = m.map { (k, v) -> "$k|$v" }.toSet()
    private fun decode(raw: Set<String>): Map<String, Int> = raw.mapNotNull { s ->
        val bar = s.lastIndexOf('|'); val n = if (bar > 0) s.substring(bar + 1).toIntOrNull() else null
        if (n == null) null else s.substring(0, bar) to n
    }.toMap()

    /** Show the Home row: the streak stands, the user has an app switched off, and has not dismissed it for this streak. */
    @Synchronized
    fun shouldShowRow(context: Context, anyAppSwitchedOff: Boolean): Boolean {
        val p = prefs(context)
        val pkgStreak = decode(p.getStringSet(KEY_PKG_STREAKS, emptySet()).orEmpty()).values.maxOrNull() ?: 0
        return anyAppSwitchedOff && maxOf(p.getInt(KEY_STREAK, 0), pkgStreak) >= THRESHOLD && !p.getBoolean(KEY_DISMISSED, false)
    }

    @Synchronized
    fun dismiss(context: Context): Boolean = prefs(context).edit().putBoolean(KEY_DISMISSED, true).commit()
}
