/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

/**
 * Shizuku's status as last read on a worker (design W3-G07 §3.2), so [com.baba.callvault.services.recording.ReadinessNoticeText.current],
 * which also runs on the main thread, can name a Shizuku cause with no binder call.
 *
 * Written where a read already happens or an event says so: ShizukuLifecycleWatcher (Shizuku died, Shizuku returned), the
 * keep-alive's Shizuku relaunch, and the keep-alive's down-diagnosis worker once a tick while the recorder is down. A reading is
 * dated when it was TAKEN (elapsed time); an older reading never replaces a newer one. Older than [FRESH_MS], never read, or from
 * a clock that went backwards: unknown, and unknown names no Shizuku cause.
 */
object ShizukuStatusCache {

    /** How long a reading stays evidence about now. */
    const val FRESH_MS = 3 * 60_000L

    data class Reading(val status: ShizukuStatus, val atMs: Long)

    @Volatile
    private var reading: Reading? = null

    @Synchronized
    fun record(status: ShizukuStatus, atMs: Long) {
        val last = reading
        if (last != null && atMs < last.atMs) return
        reading = Reading(status, atMs)
    }

    /** The status read within [FRESH_MS] before [nowMs], else null (unknown). No I/O. */
    fun fresh(nowMs: Long): ShizukuStatus? {
        val r = reading ?: return null
        return if (nowMs - r.atMs in 0..FRESH_MS) r.status else null
    }

    internal fun resetForTest() {
        reading = null
    }
}
