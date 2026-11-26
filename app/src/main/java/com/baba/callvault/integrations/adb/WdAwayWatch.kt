/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * While another mode (Shizuku) holds Wireless debugging, nothing watches the switch the way built-in mode does. This cheap observer notes that it
 * CHANGED meanwhile, so a back-and-forth (built-in, Shizuku, built-in) with the same value at the end is not mistaken for "nothing happened"
 * and an on we owned is not released (BabApps #434, the #424 residual). A process that dies while away leaves a gap nothing saw: it counts as a change.
 */
object WdAwayWatch {
    private var observer: ContentObserver? = null

    /** Set by the observer (in memory, no I/O on the main looper) and taken by the watch start's reconcile; a process death is covered by [onProcessStart]. */
    @Volatile private var sawChange = false

    /** True once if a change was seen since the last take. */
    fun takeSawChange(): Boolean { val saw = sawChange; sawChange = false; return saw }

    val hasSeenChange: Boolean get() = sawChange

    /** The application started: if the ledger says another mode has the switch, the time since the last process was unwatched, and the watch resumes. */
    fun onProcessStart(context: Context) {
        val ledger = WdLedger.of(context)
        if (!ledger.isAway) return
        ledger.noteChangedWhileAway()
        ensure(context)
    }

    /** Starts watching if the ledger says the switch is held by another mode. Safe to call twice. */
    fun ensure(context: Context) {
        // Lock order, always: the ledger (its creation lock) is taken BEFORE this object's monitor, never inside it ([WdLedger] creation calls onProcessStart).
        val app = context.applicationContext
        val ledger = WdLedger.of(app)
        ensureLocked(app, ledger)
    }

    @Synchronized
    private fun ensureLocked(app: Context, ledger: WdLedger) {
        if (observer != null) return
        if (!ledger.isAway) return
        sawChange = false
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { sawChange = true }
        }
        runCatching { app.contentResolver.registerContentObserver(Settings.Global.getUriFor("adb_wifi_enabled"), false, o) }
            .onFailure { ledger.noteChangedWhileAway(); return }
        observer = o
    }

    /** Built-in mode is watching again: this observer is no longer needed. */
    @Synchronized
    fun stop(context: Context) {
        observer?.let { runCatching { context.applicationContext.contentResolver.unregisterContentObserver(it) } }
        observer = null
    }
}
