/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * What a capture measured, waiting for its own call's end, keyed by [CaptureSessionIds] (BabApps N2-050).
 *
 * [take] returns only that session's entry and removes it; entries older than [KEEP_MS] are dropped on every call. A discarded
 * call needs no clearing: its entry can never be taken by another session, and it ages out.
 *
 * @param nowMs monotonic milliseconds; injectable so the age rule is tested without sleeping.
 */
class SessionKeyedHolder<T : Any>(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {

    private class Entry<T>(val value: T, val atMs: Long)

    private val entries = LinkedHashMap<Long, Entry<T>>() // guarded by itself

    fun publish(session: Long, value: T) {
        synchronized(entries) {
            prune()
            entries[session] = Entry(value, nowMs())
        }
    }

    /** The session's entry, once; null when it has none or it is older than [KEEP_MS]. */
    fun take(session: Long): T? = synchronized(entries) {
        prune()
        entries.remove(session)?.value
    }

    /** The session's entry WITHOUT removing it (for a fact several steps of one call's end read); null when it has none or it is too old. */
    fun peek(session: Long): T? = synchronized(entries) {
        prune()
        entries[session]?.value
    }

    fun clear(session: Long) {
        synchronized(entries) { entries.remove(session) }
    }

    private fun prune() {
        val limit = nowMs() - KEEP_MS
        entries.values.removeAll { it.atMs < limit }
    }

    companion object {
        /** A call's entry is taken within seconds of its end; two minutes covers a slow late finish and no more. */
        const val KEEP_MS = 2 * 60_000L
    }
}
