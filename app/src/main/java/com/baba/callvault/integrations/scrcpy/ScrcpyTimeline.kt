/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.scrcpy

/**
 * The presentation time of each scrcpy audio packet in the file (BabApps #432, N2-057).
 *
 * It used to be the arrival time, with any gap over 400 ms squashed to 25 ms: a delivery stall put the burst that followed
 * 1 µs apart, and a real gap was cut out of the timeline, so the file came out shorter than the call. Now:
 *  - the stream's own PTS is the timeline (made monotonic), so a stall followed by a burst keeps its real spacing;
 *  - only time the user PAUSED is taken out ([pausedNanos], the engine's running total; always 0 on the recorder's path,
 *    which has no pause);
 *  - a stream whose PTS does not advance falls back to the arrival clock for that packet, so it can never collapse.
 * Not thread-safe: the one packet thread uses it.
 */
class ScrcpyTimeline(private val pausedNanos: () -> Long = { 0L }) {
    private var firstStreamUs = -1L
    private var pausedAtFirst = 0L
    private var lastStreamUs = -1L
    private var lastOutUs = -1L
    private var lastArrivalNanos = 0L

    fun ptsUs(streamPtsUs: Long, arrivalNanos: Long): Long {
        if (firstStreamUs < 0L) {
            firstStreamUs = streamPtsUs
            pausedAtFirst = pausedNanos()
            lastStreamUs = streamPtsUs
            lastArrivalNanos = arrivalNanos
            lastOutUs = 0L
            return 0L
        }
        val paused = ((pausedNanos() - pausedAtFirst).coerceAtLeast(0L)) / 1_000L
        val base = if (streamPtsUs > lastStreamUs) {
            streamPtsUs - firstStreamUs - paused
        } else {
            lastOutUs + ((arrivalNanos - lastArrivalNanos) / 1_000L).coerceAtLeast(1L)
        }
        val out = if (base > lastOutUs) base else lastOutUs + 1L
        if (streamPtsUs > lastStreamUs) lastStreamUs = streamPtsUs
        lastArrivalNanos = arrivalNanos
        lastOutUs = out
        return out
    }
}
