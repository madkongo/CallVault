/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

/**
 * Every number of the continuation's both-sides gate and shape check in ONE place (G02-D2, coordinator decision D-6, 2026-12-03).
 *
 * These are STARTING VALUES, to be calibrated: the emulator's VOICE_CALL is one constant synthetic signal, so it cannot calibrate the
 * identical fraction or the shape time. The calibration is owed at the end-of-program OP9 session (design §5 item 6): over the real
 * calls, log part 1's and part 2's shape, the identical fraction and the mid/side dB, then set these. The time values (counted time,
 * cap) are to be set from the emulator matrix's first-non-zero distribution when `reports/g02d2-fixtures-and-d6.md` lands.
 */
object TakeoverThresholds {
    /** Counted audio (mute and hold time excluded) the gate needs before it judges the levels. 📐 starting value, calibrate. */
    const val GATE_COUNTED_MS = 2_000L

    /** The gate must finish within this much wall time, else `SIDES_TIMEOUT`. 📐 starting value, calibrate. */
    const val GATE_CAP_MS = 20_000L

    /** Part 2 is MIXED when at least this share of counted windows have L == R on every frame. 📐 starting value, calibrate on the OP9. */
    const val IDENTICAL_PERCENT = 95

    /** Counted sound a shape verdict needs (SEPARATED, or MIXED by the 6 dB rule). 📐 starting value, calibrate on the OP9. */
    const val SHAPE_MIN_SOUND_MS = 3_000L

    /** One window of the gate and of the shape meter, as the verdict's own windows. */
    const val WINDOW_MS = 100

    /** A window counts as SOUND when its peak is above this (the verdict's own dither ceiling, CaptureSilence.SILENCE_PEAK). */
    const val SOUND_PEAK = 100

    /** The takeover's own bounds (design §3.2, §3.7-B): FIRST event, first-gap upper bound, the ask, the stop. 📐 */
    const val FIRST_WAIT_MS = 2_000L
    const val ASK_BOUND_MS = 4_000L
    const val STOP_BOUND_MS = 1_000L
    const val EOF_WAIT_MS = 2_000L
    const val SINK_POLL_MS = 50L
    const val SINK_WAIT_MS = 1_000L

    /** The recorder API level that has `takeOverCapture` (slot first+49): the app sends nothing to a lower one. Equal to `RecorderServiceImpl.RECORDER_API_LEVEL`. */
    const val MIN_RECORDER_LEVEL = 3

    /** A first gap above this is not a measurement (`GAP_UNTRUSTED`). */
    const val GAP_MAX_MS = 30_000L
}
