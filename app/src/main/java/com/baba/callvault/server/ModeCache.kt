/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.atomic.AtomicReference

/**
 * The audio mode for the direct capture's reader, read OFF the reader thread (BabApps #569 round 2). The reader thread runs at urgent audio
 * priority and must never wait on a binder call: it only reads [modeNow], a cached sample that says how old it is. The encode thread calls
 * [refreshIfDue] on every pass of its loop (a pass is at most 100 ms apart), and that is the only place [read] runs.
 *
 * - The first sample is taken at once, so the call's first state is known before anything needs it.
 * - After that it is refreshed about once a second, but only while somebody [want]s it (the reader has a dead record to decide about) or
 *   the session [alwaysWanted] (a composite session needs a read every second for the whole call, for [LegacyModeGate]'s continuity).
 *   An ordinary healthy call therefore costs one binder read in total, as before.
 * - A sample older than [LegacyModeGate.MAX_READ_GAP_MS] is no answer (null), exactly like a read that was missed: the gate breaks continuity
 *   on it and an unreadable mode never lets go of the only record.
 * - If the binder stalls, only the encode thread waits: the queue in front of it holds about 5 s, and what it could not take is written as
 *   silence (#571), so the file stays on the call's clock; the reader keeps emptying the ring.
 */
internal class ModeCache(
    private val read: () -> Int?,
    private val nowMs: () -> Long,
    private val alwaysWanted: Boolean,
) {

    private class Sample(val mode: Int?, val atMs: Long)

    private val latest = AtomicReference<Sample?>(null)

    @Volatile private var wanted = alwaysWanted

    /** True once a read said `MODE_IN_CALL`; never cleared. It seeds the gate's "a call was up" for a session that never reads the mode while healthy. */
    @Volatile var everInCall = false
        private set

    /** The reader asks for fresh samples (a dead record needs a decision) or stops asking. A composite session is wanted regardless. */
    fun want(on: Boolean) { wanted = on || alwaysWanted }

    /** The last mode, or null when none was read yet, the read failed, or the sample is older than the gate's read gap. Never blocks. */
    fun modeNow(): Int? {
        val s = latest.get() ?: return null
        return if (nowMs() - s.atMs > LegacyModeGate.MAX_READ_GAP_MS) null else s.mode
    }

    /** Reads the mode when the first sample is missing, or when it is wanted and the last one is a tick old. Called from the encode thread only. */
    fun refreshIfDue() {
        val last = latest.get()
        val due = last == null || (wanted && nowMs() - last.atMs >= CaptureReopenPolicy.TICK_MS)
        if (!due) return
        val mode = runCatching { read() }.getOrNull()
        if (mode == CallMode.IN_CALL) everInCall = true
        latest.set(Sample(mode, nowMs()))
    }
}
