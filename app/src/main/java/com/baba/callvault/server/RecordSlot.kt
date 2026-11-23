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
}
