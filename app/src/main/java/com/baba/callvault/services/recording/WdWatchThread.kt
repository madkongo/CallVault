/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.Handler
import android.os.HandlerThread

/**
 * The one thread that reads Wireless debugging through the shell and commits what it saw, so the switch observer never does
 * that on the main looper (BabApps #407). It cannot come back after the service is gone: once [stop] has run, no handler is
 * handed out and nothing is posted until [start] (a new registration of the watchers) says the service is watching again.
 */
internal class WdWatchThread(private val name: String = "cv-wd-watch") {

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    var stopped = false
        private set

    /** The watchers are registered again: the thread may be created on demand. */
    fun start() = synchronized(lock) { stopped = false }

    /** The handler, created on first use; null while stopped, so a late caller never starts a thread. */
    fun handler(): Handler? = synchronized(lock) {
        if (stopped) return null
        handler ?: HandlerThread(name).apply { start() }.let { t ->
            thread = t
            Handler(t.looper).also { handler = it }
        }
    }

    fun post(work: Runnable): Boolean = handler()?.post(work) ?: false

    fun postDelayed(work: Runnable, delayMs: Long): Boolean = handler()?.postDelayed(work, delayMs) ?: false

    /** Never creates a thread just to take something off it. */
    fun removeCallbacks(work: Runnable) = synchronized(lock) { handler?.removeCallbacks(work) }

    /** Quits after the work already posted has run. */
    fun stop() = synchronized(lock) {
        stopped = true
        thread?.quitSafely()
        thread = null
        handler = null
    }
}
