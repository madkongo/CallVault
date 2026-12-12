/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.Process

/**
 * When this recorder process started, on the elapsed-realtime clock (BabApps #533 R2-2). The recorder is a bare `app_process`, which never gets
 * `Process.setStartTimes`, so `Process.getStartElapsedRealtime()` answers 0 there and an "age" built from it would be the time since boot.
 * [RecorderServer.main] stamps the start; anything else (the app's own process) falls back to the platform's value.
 */
internal object RecorderUptime {

    @Volatile private var startedAt = -1L

    /** The first call wins. */
    fun mark(nowElapsedMs: Long) {
        if (startedAt < 0L) startedAt = nowElapsedMs
    }

    /** Milliseconds since this recorder started; 0 when neither the stamp nor the platform's start time is known (never time since boot). */
    fun ageMs(nowElapsedMs: Long, platformStartElapsedMs: Long = Process.getStartElapsedRealtime()): Long = when {
        startedAt >= 0L -> (nowElapsedMs - startedAt).coerceAtLeast(0L)
        platformStartElapsedMs > 0L -> (nowElapsedMs - platformStartElapsedMs).coerceAtLeast(0L)
        else -> 0L
    }

    internal fun forgetForTest() {
        startedAt = -1L
    }
}
