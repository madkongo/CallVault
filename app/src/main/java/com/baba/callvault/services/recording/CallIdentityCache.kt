/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallAppIdentity.Kind

/**
 * The last identity read of the call in progress, so a Record tap does not ask the recorder again for what the start
 * already confirmed (G03-A §2.5, M6).
 *
 * Keyed by the detector's episode id, never a timestamp; dropped when the episode ends; never older than [maxAgeMs].
 * Only a CONFIRMED read answers for a later question. A fresh read that failed is UNKNOWN and is never answered from here.
 * Thread-safe: written by the start worker, read by the Record tap on the same worker, cleared from the main thread.
 */
internal class CallIdentityCache(private val now: () -> Long, private val maxAgeMs: Long = MAX_AGE_MS) {

    private data class Entry(val episode: Int, val atMs: Long, val verdict: CallAppIdentity.Verdict)

    /** One entry: only the call in progress is ever cached, so another episode's read cannot linger here. */
    private val entry = java.util.concurrent.atomic.AtomicReference<Entry?>(null)

    /** Episode ids only grow: a late read of an older episode never replaces a newer episode's entry. */
    fun put(episode: Int, verdict: CallAppIdentity.Verdict) {
        val next = Entry(episode, now(), verdict)
        entry.updateAndGet { cur -> if (cur != null && cur.episode > episode) cur else next }
    }

    /** The cached read of [episode] when it is CONFIRMED and young enough, else null. */
    fun confirmed(episode: Int): CallAppIdentity.Verdict? {
        val e = entry.get() ?: return null
        if (e.episode != episode || now() - e.atMs > maxAgeMs) return null
        return e.verdict.takeIf { it.identity.kind == Kind.CONFIRMED }
    }

    /**
     * The identity for a Record tap of [episode]: the cached one when CONFIRMED, else [fresh]. A failed fresh read (null) is
     * [unknown], never an older cached read.
     */
    fun forRecordTap(episode: Int, unknown: CallAppIdentity.Verdict, fresh: () -> CallAppIdentity.Verdict?): CallAppIdentity.Verdict {
        // The prompt may have waited for an answer. Never learn a mic quirk from that old silence flag.
        confirmed(episode)?.takeIf { it.silencedApp == null }?.let { return it }
        val read = fresh() ?: return unknown
        put(episode, read)
        return read
    }

    /** The episode ended: whatever it cached goes. */
    fun drop(episode: Int) {
        val e = entry.get() ?: return
        // Only that episode's entry: a newer call's read written meanwhile stays.
        if (e.episode == episode) entry.compareAndSet(e, null)
    }

    companion object {
        const val MAX_AGE_MS = 120_000L
    }
}
