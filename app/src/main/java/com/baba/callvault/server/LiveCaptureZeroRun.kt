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
 */
object LiveCaptureZeroRun {

    /** No capture is running (or it stopped publishing). */
    const val NONE = -1L

    /** The recorder predates the getter: the zero run cannot be known, so no hold probing and no part-silent verdict. */
    const val UNSUPPORTED = -2L

    private const val FRESH_MS = 3_000L

    private data class Stamp(val zeroMs: Long, val atElapsedMs: Long)

    @Volatile private var stamp = Stamp(NONE, 0L)

    fun publish(zeroMs: Long) {
        stamp = Stamp(zeroMs, SystemClock.elapsedRealtime())
    }

    fun read(): Long {
        val s = stamp
        return if (s.zeroMs >= 0 && SystemClock.elapsedRealtime() - s.atElapsedMs <= FRESH_MS) s.zeroMs else NONE
    }

    fun clear() {
        stamp = Stamp(NONE, 0L)
    }
}
