/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The call's stop, carried down to the bring-up's waits on the calling thread (W3-G06 §2.5-2.7, the G06-A r2 carry).
 *
 * A call start sets it around its `RecorderBackend.ensureRunning` with [withStop]; the launcher's wait for the heavy ADB lock and a
 * join of a run already in flight read [current]. Every other caller (keep-alive, Settings, boot) sets nothing, so it reads "never
 * stopped" and keeps exactly today's waits. Thread-local: one call's stop never reaches another thread's run.
 */
object BringUpDeadline {

    private val NEVER: () -> Boolean = { false }

    private val stop = ThreadLocal<(() -> Boolean)?>()

    /** Runs [block] with [stopWhen] as this thread's stop; the previous one is restored after, on every exit. */
    fun <T> withStop(stopWhen: () -> Boolean, block: () -> T): T {
        val previous = stop.get()
        stop.set(stopWhen)
        try {
            return block()
        } finally {
            stop.set(previous)
        }
    }

    /** This thread's stop, or one that never fires. An unreadable stop counts as not stopped (UNKNOWN keeps today's wait). */
    fun current(): () -> Boolean {
        val s = stop.get() ?: return NEVER
        return { runCatching { s() }.getOrDefault(false) }
    }

    /** Whether this thread runs under a call's stop at all (for the log). */
    fun isSet(): Boolean = stop.get() != null
}
