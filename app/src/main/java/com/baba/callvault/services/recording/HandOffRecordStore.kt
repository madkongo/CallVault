/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.utils.DurablePrefs

/**
 * BabApps #469 (round 4b): the pending hand-off marker on disk, so a process the phone kills or restarts during the call does not
 * take the "app call not recorded" decision with it ([AppCallMissWatch]). One record at most; a file of its own (not an exported
 * setting). Written with commit(): it must survive a process kill.
 *
 * @param token the hand-off's own number in the process that wrote it.
 * @param processId a number drawn once per process, so a record from an earlier process is told apart (a pid can be reused).
 * @param sinceElapsedMs elapsedRealtime when the hand-off began.
 * @param wallMs wall-clock time when it began: for the 24 h staleness and to tell a reboot apart.
 */
@DurablePrefs(offMain = "class contract: AppCallMissWatch calls it only off the main thread (the hand-off's IO coroutine, the call-session manager's IO scope, the app-start thread)")
class HandOffRecordStore(context: Context) {

    data class Record(val token: Long, val processId: Long, val sinceElapsedMs: Long, val wallMs: Long)

    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Whether it reached disk. */
    fun write(r: Record): Boolean = synchronized(LOCK) {
        prefs.edit()
            .putLong(K_TOKEN, r.token)
            .putLong(K_PROCESS, r.processId)
            .putLong(K_SINCE, r.sinceElapsedMs)
            .putLong(K_WALL, r.wallMs)
            .commit()
    }

    /** The record, or null when there is none. A partly written one reads as present with what it has (never as "none"). */
    fun read(): Record? = synchronized(LOCK) {
        if (!prefs.contains(K_TOKEN) && !prefs.contains(K_WALL)) return null
        Record(prefs.getLong(K_TOKEN, -1L), prefs.getLong(K_PROCESS, 0L), prefs.getLong(K_SINCE, 0L), prefs.getLong(K_WALL, 0L))
    }

    /** Clears the record only if it is still [token] of [processId] (a newer one is kept). Whether it cleared. */
    fun clearIf(token: Long, processId: Long): Boolean = synchronized(LOCK) {
        val r = read() ?: return false
        if (r.token != token || r.processId != processId) return false
        prefs.edit().clear().commit()
    }

    /** Clears whatever is there. Whether it reached disk. */
    fun clear(): Boolean = synchronized(LOCK) { prefs.edit().clear().commit() }

    private companion object {
        const val FILE = "cv_469_handoff_record"
        const val K_TOKEN = "token"
        const val K_PROCESS = "process"
        const val K_SINCE = "since_elapsed"
        const val K_WALL = "wall"
        val LOCK = Any()
    }
}
