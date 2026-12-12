/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.content.Context

/**
 * The counts of calls missed before the first unlock that have not finished (BabApps N2-019 r2 MEDIUM-1, r3): for each window, the window it
 * covers, how many tries it has had, and which calls were already told, and which a rule skipped (their ends). A window is written before the call log is read and
 * cleared when its count reaches a conclusion, so a read that failed, a notice that could not be seen, a call that could not be judged, a process
 * that died or a provider that hung leaves the window for [BootUnlockGap.retryPending]. Several windows can wait (one per boot): a fresh count
 * never overwrites an older one, so it can run first and the older one is retried after it (r3 Kotlin MEDIUM-2).
 *
 * Holds wall-clock times and small numbers: no call, number or name. Written with `commit()`: call only off the main thread (a durable fact).
 */
internal object UnlockCountPending {
    private const val FILE = "cv_unlock_count_pending"
    private const val KEY_WINDOWS = "windows"

    /** The windows kept at once; one more evicts the oldest, and the caller says so ([KeepResult.evicted]). */
    const val MAX_KEPT = 4

    /** [bootWallMs] and [unlockWallMs] are the window as the first count saw it (before its edge margins); [attempt] counts the tries so far. */
    data class Window(val bootWallMs: Long, val unlockWallMs: Long, val attempt: Int, val toldEnds: List<Long> = emptyList(), val skippedEnds: List<Long> = emptyList())

    /** [saved] is true when the window is on disk; [evicted] counts older windows dropped to make room. */
    data class KeepResult(val saved: Boolean, val evicted: Int)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The pending windows, oldest first (an entry that is not a whole window is left out). */
    @androidx.annotation.WorkerThread
    fun readAll(context: Context): List<Window> =
        prefs(context).getString(KEY_WINDOWS, null).orEmpty().split(';').mapNotNull(::decode).sortedBy { it.bootWallMs }

    /** Writes [window], replacing the one of the same boot. */
    @androidx.annotation.WorkerThread
    fun keep(context: Context, window: Window): KeepResult {
        val all = (readAll(context).filterNot { it.bootWallMs == window.bootWallMs } + window).sortedBy { it.bootWallMs }
        val kept = all.takeLast(MAX_KEPT)
        val saved = prefs(context).edit().putString(KEY_WINDOWS, kept.joinToString(";", transform = ::encode)).commit()
        return KeepResult(saved, all.size - kept.size)
    }

    /** Removes the window of [window]'s boot. */
    @androidx.annotation.WorkerThread
    fun clear(context: Context, window: Window) {
        val rest = readAll(context).filterNot { it.bootWallMs == window.bootWallMs }
        prefs(context).edit().putString(KEY_WINDOWS, rest.joinToString(";", transform = ::encode)).commit()
    }

    private fun encode(w: Window) = "${w.bootWallMs}|${w.unlockWallMs}|${w.attempt}|${w.toldEnds.joinToString(",")}|${w.skippedEnds.joinToString(",")}"

    /** A stored end that is not a number is dropped: the call is then counted again (a duplicate at worst), never lost. */
    private fun decode(raw: String): Window? {
        val f = raw.split('|')
        if (f.size != 4 && f.size != 5) return null
        val boot = f[0].toLongOrNull() ?: return null
        val unlock = f[1].toLongOrNull() ?: return null
        val attempt = f[2].toIntOrNull() ?: return null
        if (boot <= 0L || unlock <= boot) return null
        return Window(boot, unlock, attempt, f[3].split(',').mapNotNull { it.toLongOrNull() }, f.getOrNull(4)?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty())
    }
}
