/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The one place a capture's live microphone record is swapped in or taken out, so a record can never be left started
 * behind a stop (review C120, the suspected cause of GitHub #92: other apps record silence while CallVault is active,
 * because a hang-up or carrier-call suspend during a re-take left a started record whose indicator stayed on).
 *
 * The rule: whoever ends or suspends the capture first sets its flag, THEN [take]s the record. A feeder that has
 * opened a fresh record [install]s it with an `allowed` check evaluated under the same lock as [take], so either the
 * feeder sees the flag and disposes the fresh record itself, or [take] sees the fresh record and hands it over. No
 * interleaving leaves one behind. The lock is only ever held for the swap, never across a blocking read or start;
 * [dispose] (stop + release) runs outside it.
 */
internal class RecordSlot<T : Any>(private val dispose: (T) -> Unit) {
    private val lock = Any()

    @Volatile var current: T? = null

    /** Makes [fresh] current when [allowed] says so; otherwise disposes it now. True when it became current. */
    fun install(fresh: T, allowed: () -> Boolean): Boolean {
        val accepted = synchronized(lock) {
            if (allowed()) { current = fresh; true } else false
        }
        if (!accepted) runCatching { dispose(fresh) }
        return accepted
    }

    /** Empties the slot and hands the record to the caller to release; null when there was none. */
    fun take(): T? = synchronized(lock) {
        val record = current
        current = null
        record
    }

    /** Empties the slot only when it still holds exactly [expected]; null (and nothing changed) when it holds another record or none. */
    fun take(expected: T): T? = synchronized(lock) {
        if (current === expected) { current = null; expected } else null
    }

    /** What [swap] did: whether [fresh] became current, and the record it replaced (not released; the caller does that). */
    class Swap<T : Any>(val accepted: Boolean, val previous: T?, val hookError: Throwable? = null)

    /**
     * Like [install], but hands back the replaced record instead of leaving it, so the caller releases it only AFTER the
     * swap was accepted: a stop or suspend that got there first took (and will release) the old record itself, and
     * releasing it here first would hand it an already-released one. [whileLocked] runs under the lock when accepted
     * (the audit-id swap), so a stopper never sees the new record with the old audit id.
     */
    fun swap(fresh: T, allowed: () -> Boolean, whileLocked: () -> Unit = {}): Swap<T> {
        var previous: T? = null
        var hookError: Throwable? = null
        val accepted = synchronized(lock) {
            if (allowed()) {
                previous = current
                current = fresh
                // A throwing hook (the audit) must neither lose [previous] nor kill the feeder: reported, not thrown.
                hookError = runCatching(whileLocked).exceptionOrNull()
                true
            } else {
                false
            }
        }
        if (!accepted) runCatching { dispose(fresh) }
        return Swap(accepted, previous, hookError)
    }
}
