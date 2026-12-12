/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import kotlin.math.abs

/**
 * One clock for both sides of a composite recording: BOOTTIME (design W5-G02-D3 r1.1 §4.2a, R1-M2). The app-call parts stamp in MONOTONIC; their stamps are
 * converted by an offset that is re-measured at every segment start and every 60 s.
 */
class ClockConverter(
    /** One paired read: (monotonicBefore, boottime, monotonicAfter), taken back to back. */
    private val readPair: () -> Triple<Long, Long, Long>,
    private val tries: Int = TRIES,
    private val stepNanos: Long = STEP_NANOS,
) {
    class Rebase(val offsetNanos: Long, val step: Boolean, val gapNanos: Long)

    @Volatile var offsetNanos: Long = 0L
        private set
    private var have = false

    /**
     * Takes [tries] paired reads and keeps the one with the smallest gap between its two MONOTONIC stamps (the tightest bracket of the BOOTTIME read).
     * A change of more than [stepNanos] against the last offset is a CLOCK_STEP (the clocks moved against each other: the phone suspended, or a read was late);
     * the conversion is re-based either way, and the step is reported so it is logged.
     */
    fun rebase(): Rebase {
        var bestGap = Long.MAX_VALUE
        var best = 0L
        repeat(tries) {
            val (before, boot, after) = readPair()
            val gap = (after - before).coerceAtLeast(0L)
            if (gap < bestGap) { bestGap = gap; best = boot - (before + after) / 2 }
        }
        val step = have && abs(best - offsetNanos) > stepNanos
        offsetNanos = best; have = true
        return Rebase(best, step, bestGap)
    }

    fun monotonicToBoottime(mono: Long): Long = mono + offsetNanos

    companion object {
        const val TRIES = 3
        const val STEP_NANOS = 5_000_000L
    }
}

/** When the always-on `COMPOSITE_OFFSET` line is due: at every segment start and then every [intervalMs]. */
class OffsetLineClock(private val intervalMs: Long = 60_000L) {
    private var lastAtMs: Long? = null

    fun segmentStart(nowMs: Long) { lastAtMs = null; due(nowMs) }

    /** True when a line is due now (and the clock moves on). */
    fun due(nowMs: Long): Boolean {
        val last = lastAtMs
        if (last != null && nowMs - last < intervalMs) return false
        lastAtMs = nowMs
        return true
    }
}

/**
 * Where a stream's frames sit in time: placed by the stream's refreshed `getTimestamp` (every ~1 s), so a clock that runs fast or slow cannot make the offset grow
 * (drift is bounded by one refresh period, not by the call length). Without a timestamp (the fallback) a chunk is placed by its read moment and flagged
 * `GAP_UNTRUSTED`; NO drift correction applies there, and the drift can grow (stated in the design).
 */
class StreamClock(private val rate: Int) {
    private var refNanos = 0L
    private var refFrame = 0L
    private var haveRef = false
    private var prevRef: Pair<Long, Long>? = null

    /** The frames of the stream before the current record: a reopened record counts its frame position from 0 again. */
    private var frameBase = 0L

    /** The last measured drift of the stream's clock against BOOTTIME, in parts per million (positive: it delivers frames faster than the rate). */
    var driftPpm: Double = 0.0
        private set

    /** [timestamp] is (boottime nanos, frame position) from `getTimestamp`, or null when it failed. A failed refresh keeps the last good one. */
    fun refresh(timestamp: Pair<Long, Long>?) {
        timestamp ?: return
        val prev = prevRef
        if (prev != null && timestamp.second > prev.second && timestamp.first > prev.first) {
            val dtNanos = (timestamp.first - prev.first).toDouble()
            val nominal = (timestamp.second - prev.second) * 1e9 / rate
            driftPpm = (nominal / dtNanos - 1.0) * 1e6
        }
        prevRef = timestamp
        refNanos = timestamp.first; refFrame = timestamp.second + frameBase; haveRef = true
    }

    /**
     * A new record started (BabApps #569): its `getTimestamp` frame positions start from 0, so [frameOrigin], the stream's own frame count at that
     * moment, is added to them from now on, and the previous stamp is forgotten so no drift is computed across two records. The last reference is
     * kept: the stream's frame count advanced through the gap in step with the clock, so it still places the next chunk until a new stamp arrives.
     */
    fun rebase(frameOrigin: Long) {
        frameBase = frameOrigin
        prevRef = null
    }

    class Placed(val nanos: Long, val untrusted: Boolean)

    /** The BOOTTIME time of the first frame of a chunk. [readNanos] is when the read returned, [chunkFrames] its length: only the fallback uses them. */
    fun place(firstFrame: Long, readNanos: Long, chunkFrames: Int): Placed {
        val byRead = readNanos - chunkFrames * 1_000_000_000L / rate
        if (!haveRef) return Placed(byRead, untrusted = true)
        val byStamp = refNanos + (firstFrame - refFrame) * 1_000_000_000L / rate
        // r5 M4: a stamp that lands more than MAX_SKEW from the moment the chunk was read is a wrong stamp (a frame position that was reset or counted differently, a time in the future): the chunk is
        // placed by its read moment and flagged, so one bad `getTimestamp` can never hold the whole composite back (the caller tells the report once).
        return if (abs(byStamp - byRead) > MAX_SKEW_NANOS) Placed(byRead, untrusted = true) else Placed(byStamp, untrusted = false)
    }

    companion object { const val MAX_SKEW_NANOS = 1_000_000_000L }
}
