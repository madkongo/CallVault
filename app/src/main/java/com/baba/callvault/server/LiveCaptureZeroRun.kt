/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.SystemClock

/**
 * The capture's CURRENT run of exact digital zeros, in ms (after the first sound), published by [CaptureLevelMeter] as each
 * 100 ms window closes and read by the recording service once a second (BabApps #416). It lives in whichever process runs the
 * meter: the recorder host for the direct capture (read over the binder, `liveZeroRunMs`, present in both hosts because
 * RecorderServiceImpl is shared) or the app for the handoff encoder (read in process). One volatile stamp, so the value and
 * the time it was taken are never seen half updated; a value older than [FRESH_MS] is "no capture running".
 *
 * Two runs are kept: [read] is the run in which EVERY channel is zero (what the hold probe is gated on), [readAny] the run in
 * which ANY channel is zero (what triggers the Microphone-access read, BabApps #432).
 *
 * **Keyed by capture session (N2-066).** Each capture takes a [Session] from [begin]; only the newest session's publishes count.
 * A late handoff encoder of the LAST call keeps feeding its meter after the next call began; with one shared slot its zeros drove
 * the next call's probes. A stale session's publishes are dropped, and until the new session publishes the value reads NONE.
 */
object LiveCaptureZeroRun {

    /** No capture is running (or it stopped publishing). */
    const val NONE = -1L

    /** The recorder predates the getter: the zero run cannot be known, so no hold probing and no part-silent verdict. */
    const val UNSUPPORTED = -2L

    private const val FRESH_MS = 3_000L

    private data class Stamp(val sessionId: Long, val zeroMs: Long, val anyMs: Long, val atElapsedMs: Long)

    private val nextId = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile private var stamp = Stamp(0L, NONE, NONE, 0L)

    /** One capture's handle on the live run. */
    class Session internal constructor(private val id: Long) {
        fun publish(zeroMs: Long) = update(id) { it.copy(zeroMs = zeroMs, atElapsedMs = SystemClock.elapsedRealtime()) }
        fun publishAny(anyMs: Long) = update(id) { it.copy(anyMs = anyMs, atElapsedMs = SystemClock.elapsedRealtime()) }
    }

    /** A capture begins: every earlier session is stale from now on, and nothing is published until this one does. */
    fun begin(): Session {
        val id = nextId.incrementAndGet()
        synchronized(this) { stamp = Stamp(id, NONE, NONE, 0L) }
        return Session(id)
    }

    private fun update(id: Long, change: (Stamp) -> Stamp) {
        synchronized(this) {
            val current = stamp
            if (current.sessionId == id) stamp = change(current)
        }
    }

    fun read(): Long = fresh { it.zeroMs }

    fun readAny(): Long = fresh { it.anyMs }

    private fun fresh(pick: (Stamp) -> Long): Long {
        val s = stamp
        val value = pick(s)
        return if (value >= 0 && SystemClock.elapsedRealtime() - s.atElapsedMs <= FRESH_MS) value else NONE
    }

    fun clear() {
        synchronized(this) { stamp = Stamp(nextId.incrementAndGet(), NONE, NONE, 0L) }
    }
}
